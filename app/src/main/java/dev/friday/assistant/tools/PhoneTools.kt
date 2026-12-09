package dev.friday.assistant.tools

import android.app.Activity
import android.app.AlarmManager
import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.telecom.TelecomManager
import dev.friday.assistant.SavedContact
import dev.friday.assistant.inbox.DriveMode
import dev.friday.assistant.inbox.Inbox
import dev.friday.assistant.inbox.InboxDb
import dev.friday.assistant.inbox.Rule
import dev.friday.assistant.Settings
import dev.friday.assistant.llm.ToolCall
import dev.friday.assistant.llm.ToolOutput
import dev.friday.assistant.llm.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.abs

/**
 * The things Friday can do on the phone. Each tool has a spec (what the model sees)
 * and a handler (what the app does).
 *
 * Two rules every handler follows:
 *  - Never act on a guess. If the request is unclear (two Clock apps, two matching
 *    contacts, a misspelt name) the user picks from a list; anything that removes
 *    something asks first.
 *  - Never claim success it has not seen. Alarms are checked against the system's
 *    next-alarm record, and the result says plainly when that check could not confirm.
 */
class PhoneTools(
    private val context: Context,
    private val settings: Settings,
    private val prompts: UserPrompts,
    /** True when running from the voice service with no screen open, where some things work differently. */
    private val fromBackground: Boolean = false,
    /** True when an English voice will read the answers out; plain results are then worded in English. */
    private val english: Boolean = false,
) {
    data class ClockApp(val pkg: String, val label: String)

    /** One sentence in two languages: Hinglish for the screen, English when it will be spoken by an English voice. */
    private fun say(hi: String, en: String) = if (english) en else hi

    /** "14:05" is read out as "2:05 PM". */
    private fun clock12(hour: Int, minute: Int) =
        "${if (hour % 12 == 0) 12 else hour % 12}:${"%02d".format(minute)} ${if (hour < 12) "AM" else "PM"}"

    /** Opens another app's screen. Outside an Activity Android requires a task of its own. */
    private fun launch(intent: Intent) {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /**
     * Starts a screen. From the background (the voice service) Android refuses, but an enabled accessibility service is allowed to,
     * so when Friday's one is on it does the starting.
     */
    private fun launchAnywhere(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val helper = dev.friday.assistant.agent.FridayAccessibility.instance
        if (fromBackground && helper != null) helper.startActivity(intent) else launch(intent)
    }

    val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "set_alarm",
            "Set an alarm for the next time the clock shows this hour and minute. " +
                "Only call it once the exact time, including AM or PM, is clear.",
            schema(
                required = listOf("hour", "minute"),
                "hour" to prop("integer", "Hour in 24-hour time, 0 to 23"),
                "minute" to prop("integer", "Minute, 0 to 59"),
                "label" to prop("string", "Optional short name for the alarm"),
            ),
        ),
        ToolSpec(
            "get_next_alarm",
            "Read the time of the user's next alarm. Only the next one is visible; Android does not " +
                "let apps list all alarms.",
            JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
        ToolSpec(
            "cancel_alarm",
            "Remove the alarm at one exact time. Needs the exact hour and minute; if the user has not " +
                "given it, ask, or use get_next_alarm and check that is the one. The app asks the user to confirm.",
            schema(
                required = listOf("hour", "minute"),
                "hour" to prop("integer", "Hour in 24-hour time, 0 to 23"),
                "minute" to prop("integer", "Minute, 0 to 59"),
            ),
        ),
        ToolSpec(
            "make_call",
            "Place a phone call right away. Pass the contact's name as the user said it, or a phone number. " +
                "The app shows the user a list when the name is unclear and remembers the answer, " +
                "so do not ask the user to confirm a clear request yourself.",
            schema(
                required = listOf("name_or_number"),
                "name_or_number" to prop("string", "Contact name or phone number"),
            ),
        ),
        ToolSpec(
            "read_messages",
            "Read out the user's new WhatsApp messages and mail that matter, or the latest from one person. " +
                "Use for 'kya aaya', 'what did I miss', 'read my messages', 'Gauri ka message padho'.",
            schema(required = emptyList(), "from" to prop("string", "A sender's name; leave out for everything new")),
        ),
        ToolSpec(
            "reply_message",
            "Reply to a WhatsApp message. Pass only the exact words to send. The app reads them back and asks the user " +
                "to confirm, so never ask for confirmation yourself.",
            schema(
                required = emptyList(),
                "text" to prop("string", "The exact words to send, only if the user said them. If they did not, leave this empty and the app asks; never make words up"),
                "to" to prop("string", "Who to reply to; leave out for the message that was just read out"),
            ),
        ),
        ToolSpec(
            "digest",
            "The summary of today's WhatsApp messages and mail: who needs an answer, mail worth reading, what was skipped.",
            JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
        ToolSpec(
            "teach",
            "Record that the message just read out did or did not matter, or that a sender should always or never be read out.",
            schema(
                required = listOf("important"),
                "important" to prop("boolean", "true if it mattered, false if it did not"),
                "sender_rule" to prop("string", "always, never, or normal: how to treat this sender from now on"),
                "sender" to prop("string", "Whose rule it is; leave out for the sender of the message just read out"),
            ),
        ),
        ToolSpec(
            "drive_mode",
            "Turn drive mode on or off. While on, important messages are read out as they arrive.",
            schema(required = listOf("on"), "on" to prop("boolean", "true to turn on, false to turn off")),
        ),
        ToolSpec(
            "remember",
            "Remember a fact the user tells you about themselves, such as who someone is or a preference.",
            schema(required = listOf("fact"), "fact" to prop("string", "The fact, as a short sentence")),
        ),
        ToolSpec(
            "forget",
            "Forget remembered facts that mention these words.",
            schema(required = listOf("fact"), "fact" to prop("string", "Words from the fact to forget")),
        ),
        ToolSpec(
            "briefing",
            "The morning briefing: today's date and calendar, and what needs the user from the night. Use for 'briefing', 'aaj ka plan', 'good morning'.",
            JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
        ToolSpec(
            "doctor",
            "Check Friday's own setup (permissions, accessibility, notification access, battery) and list what is missing. Use for 'doctor', 'sab theek hai?', 'call kyun nahi laga'.",
            JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
        ToolSpec(
            "set_person",
            "Set how someone's messages are treated. By default they always come through with a loud alert and the relation spoken ('Rajat mera boss hai, " +
                "uske messages zaroor batana'). With ignore=true nothing about them is ever shown or said, because the user reads them anyway " +
                "('Gauri ke messages ignore karo'). remove=true goes back to normal.",
            schema(
                required = listOf("name"),
                "name" to prop("string", "The person's name as it shows in WhatsApp or mail"),
                "relation" to prop("string", "Who they are to the user: wife, boss, mother, friend, client..."),
                "ignore" to prop("boolean", "true when the user reads this person's messages anyway and wants no alert or reading"),
                "remove" to prop("boolean", "true to stop treating this person as special"),
            ),
        ),
        ToolSpec(
            "quiet_hours",
            "Set the hours when Friday sleeps by herself, such as office time; she then answers only to 'Friday wake up'. " +
                "Pass from and to as 24-hour HH:mm. Pass off=true to turn it off. Use for 'office me 10 se 7 tak so jao'.",
            schema(
                required = emptyList(),
                "from" to prop("string", "Start, HH:mm, for example 10:00"),
                "to" to prop("string", "End, HH:mm, for example 19:00"),
                "off" to prop("boolean", "true to turn automatic sleep off"),
            ),
        ),
        ToolSpec(
            "open_app",
            "Open an installed app by its name, such as Snapchat, Instagram, YouTube, Maps, Camera. Use for 'Snapchat open karo', 'open Instagram'.",
            schema(required = listOf("name"), "name" to prop("string", "The app's name as the user said it")),
        ),
        ToolSpec(
            "whatsapp_call",
            "Call a contact THROUGH WhatsApp (voice or video), not the normal phone line. Use when the user says 'WhatsApp pe call karo' " +
                "or 'WhatsApp video call'. For an ordinary call use make_call instead.",
            schema(
                required = listOf("name"),
                "name" to prop("string", "The contact's name"),
                "video" to prop("boolean", "true for a video call, false or left out for a voice call"),
            ),
        ),
        ToolSpec(
            "send_whatsapp",
            "Send a NEW WhatsApp message to a contact by name or number: opens the chat and presses Send. Use for 'Gauri ko WhatsApp pe bolo ki …', " +
                "'WhatsApp message karo …'. The app reads the words back and asks the user to confirm, so never ask yourself.",
            schema(
                required = listOf("to", "text"),
                "to" to prop("string", "The contact's name or a phone number"),
                "text" to prop("string", "The exact words to send, only what the user said; never make words up"),
            ),
        ),
        ToolSpec(
            "web_search",
            "Look something up on the web right now: bus or train options and prices, flight fares, opening hours, news, " +
                "anything the phone's own tools cannot answer. Ask it the full question with every detail (route, date, number of people, " +
                "what matters: cheapest, best rated, sleeper). It returns facts with source links; use them, never answer such questions from memory.",
            schema(required = listOf("question"), "question" to prop("string", "The complete question to search for, in English")),
        ),
        ToolSpec(
            "studio_status",
            "The live state of the user's content studio (their YouTube and Instagram channels run by a bot on their laptop): " +
                "how many videos are uploaded, how many are on Instagram, and the real views, comments and top videos. " +
                "Use for 'studio ka status', 'channels kaise chal rahe hain', 'kitne views aaye', 'kya baaki hai', and to analyse what works.",
            JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
        ToolSpec(
            "studio_do",
            "Send ONE safe command to the studio bot. Allowed: status, stats (refresh the real YouTube numbers), " +
                "igman interview|kahani|gta (shows how many videos wait for Instagram), igsend interview|kahani|gta N (the bot sends N videos with caption " +
                "and first comment to the user's Telegram so they can post them by hand), iglist interview|kahani|gta, igdone ID (mark a video as posted on Instagram). " +
                "It can never upload or publish anything; for that the user taps Haan in Telegram.",
            schema(required = listOf("command"), "command" to prop("string", "One command from the allowed list, e.g. 'igsend kahani 3'")),
        ),
        ToolSpec(
            "open_link",
            "Open a web link (a booking page, a map, a search page) on the phone. Use after web_search when the user wants to book or see it.",
            schema(required = listOf("url"), "url" to prop("string", "A full https link taken from search results; never invent one")),
        ),
        ToolSpec(
            "play_song",
            "Play a song by name in the user's music app. Use for 'play Kesariya', 'Kesariya bajao', 'Arijit ka koi gaana chalao'. " +
                "Pass only the song name and/or singer as said; never invent one.",
            schema(required = listOf("song"), "song" to prop("string", "The song name and/or singer, as the user said it")),
        ),
        ToolSpec(
            "music_control",
            "Control whatever music or video is playing on the phone: pause, resume (play), next song, previous song.",
            schema(
                required = listOf("action"),
                "action" to prop("string", "One of: pause, play, next, previous"),
            ),
        ),
        ToolSpec(
            "flashlight",
            "Turn the phone's flashlight (torch) on or off.",
            schema(
                required = listOf("on"),
                "on" to prop("boolean", "true to turn on, false to turn off"),
            ),
        ),
    )

    suspend fun run(call: ToolCall): ToolOutput {
        if (!settings.master) return ToolOutput("Friday abhi OFF hai. Upar ke ON/OFF button se chalu karo.", final = true)
        val text = try {
            when (call.name) {
                "set_alarm" -> setAlarm(call.args)
                "get_next_alarm" -> nextAlarmText()
                "cancel_alarm" -> cancelAlarm(call.args)
                "make_call" -> makeCall(call.args.optString("name_or_number"))
                "flashlight" -> flashlight(call.args.optBoolean("on", true))
                "read_messages" -> Inbox.readNew(context, call.args.optString("from").takeIf { it.isNotBlank() }, english)
                "reply_message" -> replyMessage(call.args.optString("to"), call.args.optString("text"))
                "digest" -> Inbox.digest(context, english)
                "doctor" -> Doctor.report(context)
                "briefing" -> dev.friday.assistant.inbox.Briefing.text(context)
                "set_person" -> setPerson(call.args)
                "quiet_hours" -> quietHours(call.args)
                "open_app" -> openApp(call.args.optString("name"))
                "whatsapp_call" -> whatsappCall(call.args.optString("name"), call.args.optBoolean("video", false))
                "send_whatsapp" -> sendWhatsapp(call.args.optString("to"), call.args.optString("text"))
                "web_search" -> webSearch(call.args.optString("question"))
                "studio_status" -> dev.friday.assistant.tools.Studio.status(settings.studioPair)
                "studio_do" -> dev.friday.assistant.tools.Studio.command(settings.studioPair, call.args.optString("command"))
                "open_link" -> openLink(call.args.optString("url"))
                "play_song" -> playSong(call.args.optString("song"))
                "music_control" -> musicControl(call.args.optString("action"))
                "who_calling" -> dev.friday.assistant.inbox.CallerInfo.now()?.let { "$it call kar raha hai." } ?: "Abhi koi call nahi aa raha."
                "teach" -> teach(call.args)
                "drive_mode" -> driveMode(call.args.optBoolean("on", true))
                "remember" -> remember(call.args.optString("fact"))
                "forget" -> forget(call.args.optString("fact"))
                else -> "Error: '${call.name}' naam ka koi tool nahi hai"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "Error: ${e.message ?: e.javaClass.simpleName}"
        }
        // A plain result is shown to the user as it is. Errors, and anything written for the model
        // ("User ko ... bolo"), go back to the model to put into words; so does get_next_alarm,
        // which only exists to give the model something to ask the user about.
        val forModel = call.name == "get_next_alarm" || call.name == "web_search" || call.name == "studio_status" || call.name == "studio_do" || text.startsWith("Error:") ||
            text.contains("user ko", ignoreCase = true) || text.contains("user se", ignoreCase = true)
        return ToolOutput(text, final = !forModel)
    }

    // ---- Alarm ------------------------------------------------------------

    /** Every app that can set alarms. Phones often have two (the maker's Clock and Google's). */
    @Suppress("DEPRECATION")
    fun clockApps(): List<ClockApp> {
        val pm = context.packageManager
        return pm.queryIntentActivities(Intent(AlarmClock.ACTION_SET_ALARM), 0)
            .map { ClockApp(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
            .distinctBy { it.pkg }
    }

    /**
     * With two Clock apps Android shows its own chooser, which a voice assistant cannot answer,
     * so the alarm is never set. Friday asks once, remembers, and then addresses that app directly.
     */
    private suspend fun pickClockApp(apps: List<ClockApp>): ClockApp? {
        if (apps.size == 1) return apps[0]
        settings.alarmPackage?.let { saved -> apps.firstOrNull { it.pkg == saved }?.let { return it } }
        val index = prompts.choose(say("Alarm kaunsi Clock app mein lagaun?", "Which clock app should I use?"), apps.map { it.label }) ?: return null
        settings.alarmPackage = apps[index].pkg
        return apps[index]
    }

    private fun alarmManager() = context.getSystemService(AlarmManager::class.java)

    /** The next moment the clock shows [hour]:[minute]. */
    private fun nextOccurrence(hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= System.currentTimeMillis()) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    private fun isAt(trigger: Long?, expected: Long) = trigger != null && abs(trigger - expected) < 60_000

    /** Polls the system's next-alarm record for up to three seconds. */
    private suspend fun waitFor(condition: (Long?) -> Boolean): Boolean {
        repeat(10) {
            if (condition(alarmManager().nextAlarmClock?.triggerTime)) return true
            delay(300)
        }
        return condition(alarmManager().nextAlarmClock?.triggerTime)
    }

    private fun time(hour: Int, minute: Int) = "%02d:%02d".format(hour, minute)

    private fun readTime(args: JSONObject): Pair<Int, Int>? {
        if (!args.has("hour") || !args.has("minute")) return null
        val hour = args.optInt("hour", -1)
        val minute = args.optInt("minute", -1)
        return if (hour in 0..23 && minute in 0..59) hour to minute else null
    }

    private suspend fun setAlarm(args: JSONObject): String {
        val (hour, minute) = readTime(args) ?: return "Error: alarm ka sahi hour (0-23) aur minute (0-59) chahiye"
        val apps = clockApps()
        if (apps.isEmpty()) return "Error: is phone mein alarm ke liye koi Clock app nahi mili"
        val app = pickClockApp(apps) ?: return say("Theek hai, Clock app nahi chuni isliye alarm nahi lagaya", "Okay, I have not set the alarm because no clock app was chosen.")

        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .setPackage(app.pkg)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        args.optString("label").takeIf { it.isNotBlank() }?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        try {
            launch(intent)
        } catch (e: ActivityNotFoundException) {
            return "Error: ${app.label} alarm set nahi kar payi"
        }
        val expected = nextOccurrence(hour, minute)
        return if (waitFor { isAt(it, expected) }) {
            say("Alarm ${time(hour, minute)} ka ${app.label} mein set ho gaya (system ne confirm kiya)", "Alarm set for ${clock12(hour, minute)}.")
        } else {
            "Alarm ${time(hour, minute)} ke liye request ${app.label} ko bheji, par confirm nahi ho paya " +
                "(ho sakta hai koi aur alarm pehle ho). User ko Clock app mein check karne ko bolo"
        }
    }

    private fun nextAlarmText(): String {
        val trigger = alarmManager().nextAlarmClock?.triggerTime ?: return "Koi alarm set nahi hai"
        val cal = Calendar.getInstance().apply { timeInMillis = trigger }
        val today = Calendar.getInstance()
        val tomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
        fun sameDay(a: Calendar, b: Calendar) =
            a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        val day = when {
            sameDay(cal, today) -> "aaj"
            sameDay(cal, tomorrow) -> "kal"
            else -> "%02d/%02d".format(cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH) + 1)
        }
        val hhmm = time(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
        return "Agla alarm $day $hhmm baje hai. Sirf agla alarm dikhta hai, baaki alarms ki list Android nahi deta"
    }

    private suspend fun cancelAlarm(args: JSONObject): String {
        val (hour, minute) = readTime(args)
            ?: return "Error: kaunsa alarm? Exact hour aur minute chahiye. User se poocho"
        val label = time(hour, minute)
        // The question is asked by the app, not left to the model, so a destructive step
        // can never happen on a guess.
        if (!prompts.confirm(say("$label ka alarm hata du?", "Should I remove the ${clock12(hour, minute)} alarm?"), say("Haan, hata do", "Yes, remove it"))) {
            return say("Theek hai, alarm nahi hataya", "Okay, I have not removed the alarm.")
        }
        val apps = clockApps()
        if (apps.isEmpty()) return "Error: is phone mein koi Clock app nahi mili"
        val app = pickClockApp(apps) ?: return say("Theek hai, Clock app nahi chuni isliye kuch nahi hataya", "Okay, nothing was removed because no clock app was chosen.")

        val expected = nextOccurrence(hour, minute)
        val wasNext = isAt(alarmManager().nextAlarmClock?.triggerTime, expected)
        val intent = Intent(AlarmClock.ACTION_DISMISS_ALARM)
            .setPackage(app.pkg)
            .putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_TIME)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
        try {
            launch(intent)
        } catch (e: ActivityNotFoundException) {
            return "Error: ${app.label} alarm hatane ki request nahi leti. User ko Clock app se haath se hatana hoga"
        }
        if (!wasNext) {
            return "Hatane ki request ${app.label} ko bheji, par confirm nahi kar sakta kyunki ye agla alarm nahi hai. " +
                "User ko Clock app mein check karne ko bolo"
        }
        return if (waitFor { !isAt(it, expected) }) {
            say("$label ka alarm hat gaya (system ne confirm kiya)", "Removed the ${clock12(hour, minute)} alarm.")
        } else {
            "$label ka alarm abhi bhi agla alarm dikh raha hai, ${app.label} ne request nahi maani. " +
                "User ko Clock app se haath se hatana hoga"
        }
    }

    // ---- Call -------------------------------------------------------------

    private data class Contact(val name: String, val numbers: List<String>, val score: Int)

    private fun digits(number: String) = number.filter { it.isDigit() }
    private fun sameNumber(a: String, b: String) = digits(a) == digits(b)

    private suspend fun makeCall(target: String): String {
        val raw = target.trim()
        if (raw.isEmpty()) return "Error: kisko call karna hai?"

        // A number needs no lookup.
        if (Regex("^[+0-9 ()-]{5,}$").matches(raw)) return placeCall(raw, raw)

        if (!prompts.ensureContacts()) {
            return "Error: contacts ki permission nahi mili, naam se call nahi kar sakta. Number bolo"
        }
        val book = loadContacts()
        val key = normalize(raw)

        // A choice the user made before is never asked again, as long as that contact still exists.
        settings.savedContact(key)?.let { saved ->
            if (book[saved.name]?.any { sameNumber(it, saved.number) } == true) return placeCall(saved.number, saved.name)
        }

        val matches = rank(book, raw)
        if (matches.isEmpty()) return "Error: '$raw' se milta koi contact nahi mila. User se poocho kaunsa naam hai"

        // One clear match is called at once. Anything fuzzy, or several candidates, is the user's
        // call to make from a list, never a guess, and the answer is remembered.
        var userChose = false
        val sure = matches.singleOrNull()?.takeIf { it.score <= 1 }
        val contact = sure ?: run {
            userChose = true
            val index = prompts.choose(say("Kisko call karun?", "Who should I call?"), matches.map { it.name })
                ?: return say("Theek hai, call nahi kiya", "Okay, I will not call.")
            matches[index]
        }
        val number = if (contact.numbers.size == 1) {
            contact.numbers[0]
        } else {
            userChose = true
            val index = prompts.choose(say("${contact.name}: kaunsa number?", "Which number for ${contact.name}?"), contact.numbers)
                ?: return say("Theek hai, call nahi kiya", "Okay, I will not call.")
            contact.numbers[index]
        }
        if (userChose) settings.saveContact(key, SavedContact(contact.name, number))
        return placeCall(number, contact.name)
    }

    /**
     * Places the call and CHECKS that it started (the phone is in a call within a few seconds), trying the next way when it did not.
     * It never says "calling" for a call that did not start.
     */
    private suspend fun placeCall(number: String, who: String): String {
        val clean = number.filter { it.isDigit() || it == '+' }
        val uri = Uri.fromParts("tel", clean, null)
        val log = { m: String -> dev.friday.assistant.voice.VoiceLog.add(context, "Call: $m") }
        log("$who $clean (background=$fromBackground)")
        if (!prompts.ensureCallPhone()) {
            log("CALL_PHONE permission nahi hai")
            return try {
                launchAnywhere(Intent(Intent.ACTION_DIAL, uri))
                "Call ki permission nahi mili, isliye dialer $who ke number ke saath khola; user ko call ka button dabana hai"
            } catch (e: Exception) {
                "Error: call ki permission nahi hai aur dialer bhi nahi khul paya. User ko Settings me Friday ko Phone permission deni hai"
            }
        }
        val ways: List<Pair<String, () -> Unit>> = listOf(
            "telecom" to { context.getSystemService(TelecomManager::class.java).placeCall(uri, Bundle()) },
            "intent" to { launchAnywhere(Intent(Intent.ACTION_CALL, uri)) },
        )
        for ((name, go) in ways) {
            val failure = runCatching { go() }.exceptionOrNull()
            if (failure != null) { log("$name fail hua: ${failure.message}"); continue }
            when (callState()) {
                true -> { log("$name se call shuru ho gayi"); return say("$who ko call lagayi ja rahi hai.", "Calling $who.") }
                null -> { log("$name: call shuru hui ya nahi, pata nahi chal paya"); return say("$who ko call lagayi (confirm nahi ho paya).", "Calling $who.") }
                false -> log("$name se call shuru nahi hui")
            }
        }
        return "Error: $who ko call shuru nahi hui. User ko batao ki Friday ko Phone permission aur 'koi bhi app ke upar dikhne' ki permission Settings me deni hai"
    }

    /** True once the phone is in a call, false if none started within 6 s, null when it cannot tell. */
    private suspend fun callState(): Boolean? {
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        val telecom = context.getSystemService(TelecomManager::class.java)
        var readable = false
        repeat(12) {
            delay(500)
            val inCall = runCatching { telecom.isInCall }.also { if (it.isSuccess) readable = true }.getOrDefault(false)
            if (inCall || audio.mode == android.media.AudioManager.MODE_IN_CALL || audio.mode == android.media.AudioManager.MODE_RINGTONE) return true
        }
        return if (readable) false else null
    }

    /** Every contact with a phone number: display name to its distinct numbers. */
    private suspend fun loadContacts(): Map<String, List<String>> = withContext(Dispatchers.IO) {
        val book = linkedMapOf<String, MutableList<String>>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                val number = c.getString(1) ?: continue
                val list = book.getOrPut(name) { mutableListOf() }
                if (list.none { sameNumber(it, number) }) list += number
            }
        }
        book
    }

    /**
     * Best matches first. Names are compared with punctuation, emoji and doubled letters removed,
     * so "matashree" finds "Maatashree ❤️". Score 0 is the same name, 1 contains it, 2 is a near miss.
     */
    private fun rank(book: Map<String, List<String>>, query: String): List<Contact> {
        val q = normalize(query)
        if (q.isEmpty()) return emptyList()
        return book.mapNotNull { (name, numbers) ->
            val n = normalize(name)
            val score = when {
                n == q -> 0
                n.length >= 3 && (n.contains(q) || q.contains(n)) -> 1
                nearMiss(name, query) -> 2
                else -> return@mapNotNull null
            }
            Contact(name, numbers, score)
        }.sortedWith(compareBy({ it.score }, { it.name })).take(6)
    }

    /** Lowercase letters and digits only, with runs of the same character collapsed to one. */
    private fun normalize(s: String): String {
        val sb = StringBuilder()
        s.lowercase().codePoints().forEach { cp ->
            if (Character.isLetterOrDigit(cp)) {
                val last = if (sb.isEmpty()) -1 else sb.codePointBefore(sb.length)
                if (cp != last) sb.appendCodePoint(cp)
            }
        }
        return sb.toString()
    }

    /** True when some word of the name is a spelling slip away from the whole query. */
    private fun nearMiss(name: String, query: String): Boolean {
        val q = normalize(query)
        if (q.length < 4) return false
        val allowed = if (q.length >= 8) 2 else 1
        return name.split(Regex("\\s+")).map { normalize(it) }.any {
            it.length >= 3 && editDistance(it, q) <= allowed
        }
    }

    private fun editDistance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1).also { it[0] = i }
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev[b.length]
    }

    // ---- Inbox ------------------------------------------------------------

    private suspend fun replyMessage(to: String, text: String): String {
        val event = Inbox.replyTarget(context, to.takeIf { it.isNotBlank() })
            ?: return say("Reply dene layak koi message nahi mila", "I couldn't find a message I can reply to.")
        var body = text.trim()
        if (body.isEmpty()) {
            // The words were not said, so ask for them rather than let anything be made up.
            body = prompts.ask(say("${event.sender} ko kya likhu?", "What should I say to ${event.sender}?"))?.trim().orEmpty()
            if (body.isEmpty()) return say("Theek hai, reply nahi bheja.", "Okay, I have not sent a reply.")
        }
        return Inbox.confirmAndSend(context, event, body, prompts, english)
    }

    private fun teach(args: JSONObject): String {
        val db = InboxDb.get(context)
        val last = db.event(Inbox.lastEventId)
        val rule = args.optString("sender_rule").lowercase()
        if (rule == "always" || rule == "never" || rule == "normal") {
            val named = args.optString("sender").takeIf { it.isNotBlank() }
            val target = named?.let { db.fromSender(it, 1).firstOrNull() } ?: last
                ?: return say("Kiska rule? Pehle kuch padh ke sunao ya naam batao", "Whose rule? Read something out first, or tell me the name.")
            val value = when (rule) { "always" -> Rule.ALWAYS; "never" -> Rule.NEVER; else -> Rule.NONE }
            Inbox.setSenderRule(context, target.senderKey, target.sender, value)
            return when (rule) {
                "always" -> say("${target.sender} ko hamesha padhungi.", "I will always read ${target.sender} out.")
                "never" -> say("${target.sender} ko ab nahi padhungi.", "I will not read ${target.sender} out any more.")
                else -> say("${target.sender} ke liye rule hata diya.", "${target.sender} is back to normal.")
            }
        }
        if (last == null) return say("Pehle kuch padh ke sunaya hi nahi, kis par feedback du?", "I haven't read anything out yet, so there is nothing to mark.")
        val mattered = args.optBoolean("important", true)
        Inbox.feedback(context, last.id, mattered)
        return if (mattered) say("Samajh gayi, aisa message zaroori maanungi.", "Noted. I will treat messages like that as important.")
        else say("Samajh gayi, aise kam padhungi.", "Noted. I will read fewer like that.")
    }

    private fun driveMode(on: Boolean): String {
        DriveMode.set(context, on, "voice")
        return if (on) say("Drive mode on. Zaroori messages padh ke sunaungi.", "Drive mode on. I will read important messages out.")
        else say("Drive mode off.", "Drive mode off.")
    }

    private fun remember(fact: String): String {
        if (fact.isBlank()) return "Error: kya yaad rakhna hai?"
        InboxDb.get(context).putFact(fact.trim())
        return say("Yaad rakh liya.", "I'll remember that.")
    }

    private fun forget(words: String): String {
        val removed = InboxDb.get(context).forgetFacts(words)
        return if (removed == 0) say("Aisa kuch yaad nahi tha.", "I didn't have anything like that.")
        else say("Bhool gayi.", "Forgotten.")
    }

    // ---- People and quiet hours -----------------------------------------------------

    private fun setPerson(args: JSONObject): String {
        val name = args.optString("name").trim()
        if (name.isEmpty()) return say("Kiski baat kar rahe ho?", "Who do you mean?")
        if (args.optBoolean("remove", false)) {
            return if (dev.friday.assistant.inbox.People.remove(context, name)) say("$name ko ab khaas nahi maanungi.", "$name is no longer special.")
            else say("$name pehle se khaas nahi tha.", "$name was not on the list.")
        }
        val relation = args.optString("relation").trim()
        if (args.optBoolean("ignore", false)) {
            dev.friday.assistant.inbox.People.set(context, name, relation, ignore = true)
            return say("Theek hai, $name ke messages ab nahi dikhaungi, na bolungi.", "Okay, I will stay quiet about $name's messages.")
        }
        dev.friday.assistant.inbox.People.set(context, name, relation)
        val who = if (relation.isNotEmpty()) "$name, aapki $relation," else name
        return say("Theek hai, $who ka message kabhi miss nahi hoga, turant alert aayega.", "Done. Messages from $name always come through with an alert.")
    }

    private fun quietHours(args: JSONObject): String {
        if (args.optBoolean("off", false)) {
            settings.quietFrom = ""; settings.quietTo = ""
            return say("Auto sleep band kar diya.", "Automatic sleep is off.")
        }
        val from = args.optString("from").trim()
        val to = args.optString("to").trim()
        val ok = { t: String -> Regex("^([01]?\\d|2[0-3]):[0-5]\\d$").matches(t) }
        if (!ok(from) || !ok(to)) return "Error: samay HH:mm me chahiye (jaise 10:00 se 19:00); user se poocho kab se kab tak"
        settings.quietFrom = from; settings.quietTo = to
        return say(
            "Theek hai, $from se $to tak main so jaungi. Tab sirf 'Friday wake up' sunungi.",
            "Okay, I will sleep from $from to $to. Say Friday wake up to wake me.",
        )
    }

    // ---- Open an app -------------------------------------------------------------

    private suspend fun openApp(name: String): String {
        val wanted = normalize(name)
        if (wanted.isEmpty()) return say("Kaunsa app kholna hai?", "Which app should I open?")
        val pm = context.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }.distinctBy { it.first }
        val ranked = apps.mapNotNull { (pkg, label) ->
            val n = normalize(label)
            val score = when {
                n == wanted -> 0
                n.startsWith(wanted) || wanted.startsWith(n) && n.length >= 3 -> 1
                n.contains(wanted) && wanted.length >= 3 -> 2
                else -> return@mapNotNull null
            }
            Triple(pkg, label, score)
        }.sortedWith(compareBy({ it.third }, { it.second }))
        if (ranked.isEmpty()) return "Error: '$name' naam ka koi app nahi mila"
        val best = ranked.first()
        val tied = ranked.filter { it.third == best.third }
        val pick = if (tied.size == 1) best else {
            val i = prompts.choose(say("Kaunsa app?", "Which app?"), tied.take(4).map { it.second })
                ?: return say("Theek hai, kuch nahi khola.", "Okay, I opened nothing.")
            tied[i]
        }
        val intent = pm.getLaunchIntentForPackage(pick.first) ?: return "Error: ${pick.second} khul nahi sakta"
        return try {
            launchAnywhere(intent)
            say("${pick.second} khol diya.", "Opening ${pick.second}.")
        } catch (e: Exception) {
            "Error: ${pick.second} khul nahi paya (${e.message ?: "phone ne roka"}); screen band ho to Android background se app nahi kholne deta"
        }
    }

    // ---- WhatsApp call -----------------------------------------------------------

    /**
     * WhatsApp adds a hidden "voice call" and "video call" row to every contact that uses it. Opening that row starts the call in WhatsApp
     * itself, with no tapping.
     */
    private suspend fun whatsappCall(name: String, video: Boolean): String {
        val raw = name.trim()
        if (raw.isEmpty()) return say("Kisko WhatsApp call karun?", "Who should I call on WhatsApp?")
        if (!prompts.ensureContacts()) return "Error: contacts ki permission nahi mili"
        val book = loadContacts()
        val key = normalize(raw)
        // The same choice as for ordinary calls: once "office" meant "Me Office", it is not asked again.
        val remembered = settings.savedContact(key)?.let { saved -> book[saved.name]?.let { Contact(saved.name, it, 0) } }
        val matches = if (remembered != null) listOf(remembered) else rank(book, raw)
        if (matches.isEmpty()) return "Error: '$raw' se milta koi contact nahi mila. User se poocho kaunsa naam hai"
        val contact = matches.singleOrNull()?.takeIf { it.score <= 1 } ?: run {
            val i = prompts.choose(say("Kisko WhatsApp call karun?", "Who should I call?"), matches.map { it.name })
                ?: return say("Theek hai, call nahi kiya", "Okay, I will not call.")
            settings.saveContact(key, SavedContact(matches[i].name, matches[i].numbers.firstOrNull().orEmpty()))
            matches[i]
        }
        val mime = if (video) "vnd.android.cursor.item/vnd.com.whatsapp.video.call" else "vnd.android.cursor.item/vnd.com.whatsapp.voip.call"
        val rowId = withContext(Dispatchers.IO) {
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI, arrayOf(ContactsContract.Data._ID),
                "${ContactsContract.Data.MIMETYPE}=? AND ${ContactsContract.Data.DISPLAY_NAME}=?", arrayOf(mime, contact.name), null,
            )?.use { if (it.moveToFirst()) it.getLong(0) else null }
        } ?: return "Error: ${contact.name} ke paas WhatsApp nahi mila (ya WhatsApp ne contact sync nahi kiya)"
        return try {
            launchAnywhere(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(Uri.parse("content://com.android.contacts/data/$rowId"), mime)
                    .setPackage("com.whatsapp"),
            )
            say("${contact.name} ko WhatsApp ${if (video) "video " else ""}call lagayi ja rahi hai.", "Calling ${contact.name} on WhatsApp.")
        } catch (e: Exception) {
            "Error: WhatsApp call shuru nahi hui (${e.message ?: "phone ne roka"}); screen band ho to Android background se WhatsApp nahi kholne deta"
        }
    }

    // ---- New WhatsApp message --------------------------------------------------

    private suspend fun sendWhatsapp(to: String, text: String): String {
        val words = text.trim()
        if (to.isBlank()) return say("Kisko bhejna hai?", "Who should I message?")
        if (words.isEmpty()) {
            val asked = prompts.ask(say("${to.trim()} ko kya likhu?", "What should I say to ${to.trim()}?"))?.trim().orEmpty()
            if (asked.isEmpty()) return say("Theek hai, message nahi bheja.", "Okay, I have not sent it.")
            return sendWhatsapp(to, asked)
        }
        if (!dev.friday.assistant.agent.FridayAccessibility.tryEnable(context)) {
            // Android lets nobody switch this on for the user. Open the one page where it is a single tap.
            try {
                launch(dev.friday.assistant.agent.FridayAccessibility.settingsIntent(context))
            } catch (e: Exception) {
                runCatching { launch(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
            return "Error: Accessibility abhi band hai. Maine uska page khol diya hai. User ko batao: Friday ko On kare, phir wahi message dobara bole"
        }
        if (!dev.friday.assistant.agent.FridayAccessibility.isEnabled(context)) kotlinx.coroutines.delay(1_200) // the service needs a moment to start
        // Who: a number is used as it is; a name goes through the same contact matching as calls.
        val raw = to.trim()
        val number: String
        val name: String
        if (Regex("^[+0-9 ()-]{5,}$").matches(raw)) {
            number = raw; name = raw
        } else {
            if (!prompts.ensureContacts()) return "Error: contacts ki permission nahi mili, naam se message nahi bhej sakta. Number bolo"
            val book = loadContacts()
            val matches = rank(book, raw)
            if (matches.isEmpty()) return "Error: '$raw' se milta koi contact nahi mila. User se poocho kaunsa naam hai"
            val contact = matches.singleOrNull()?.takeIf { it.score <= 1 } ?: run {
                val i = prompts.choose(say("Kisko bhejun?", "Who should I message?"), matches.map { it.name })
                    ?: return say("Theek hai, message nahi bheja.", "Okay, I have not sent it.")
                matches[i]
            }
            number = if (contact.numbers.size == 1) contact.numbers[0] else {
                val i = prompts.choose(say("${contact.name}: kaunsa number?", "Which number for ${contact.name}?"), contact.numbers)
                    ?: return say("Theek hai, message nahi bheja.", "Okay, I have not sent it.")
                contact.numbers[i]
            }
            name = contact.name
        }
        if (!prompts.confirm(say("$name ko WhatsApp pe bhejun: $words ?", "Send to $name on WhatsApp: $words ?"), say("Bhejo", "Send"))) {
            return say("Theek hai, message nahi bheja.", "Okay, I have not sent it.")
        }
        var d = digits(number)
        if (d.length == 10) d = "91$d" // a local number: India
        val pending = dev.friday.assistant.agent.WhatsAppSend.start(words)
        try {
            launchAnywhere(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$d?text=" + Uri.encode(words))).setPackage("com.whatsapp"),
            )
        } catch (e: Exception) {
            dev.friday.assistant.agent.WhatsAppSend.clear()
            return "Error: WhatsApp khul nahi paya (${e.message ?: "phone ne roka"}). User ko khud WhatsApp kholna hoga"
        }
        val sent = kotlinx.coroutines.withTimeoutOrNull(15_000) { pending.done.await() } == true
        dev.friday.assistant.agent.WhatsAppSend.clear()
        return if (sent) say("$name ko message bhej diya.", "Sent to $name.")
        else "Error: WhatsApp khula par Send ka button nahi dikha. User ko Send khud dabana hoga"
    }

    // ---- Web ----------------------------------------------------------------

    private suspend fun webSearch(question: String): String {
        if (question.isBlank()) return "Error: kya dhoondhna hai, ye nahi bataya"
        // Tavily first when there is a key (it has its own quota), then Gemini's built-in Google Search.
        val tavily = if (settings.tavilyKey.isNotBlank()) dev.friday.assistant.llm.WebSearch.tavily(settings.tavilyKey, question) else null
        if (tavily != null && tavily.isSuccess) return tavily.getOrThrow()
        return dev.friday.assistant.llm.WebSearch.search(settings.geminiKey, settings.geminiModels, question).getOrElse {
            "Error: web search nahi chali (${it.message ?: it.javaClass.simpleName})"
        }
    }

    /** Opens a link in the browser. From the background Android refuses, so then the link is only handed back to be tapped in the chat. */
    private fun openLink(url: String): String {
        val link = url.trim()
        if (!link.startsWith("https://")) return "Error: sirf https link khul sakta hai"
        return try {
            launchAnywhere(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
            "Link khol diya: $link"
        } catch (e: Exception) {
            "Link nahi khula: $link"
        }
    }

    // ---- Music ------

    /** Asks the music app (my own, package app.music.player) to search and play. It answers nothing back, so this only says it was asked. */
    private fun playSong(song: String): String {
        val name = song.trim()
        if (name.isEmpty()) return "Kaunsa gaana bajana hai? Naam bolo."
        context.sendBroadcast(
            android.content.Intent("app.music.PLAY_QUERY").setPackage("app.music.player").putExtra("q", name),
        )
        return "$name chala rahi hu."
    }

    /** Sends the same media key an earphone button sends; whichever app is playing (the music app, YouTube) obeys it. */
    private fun musicControl(action: String): String {
        val (code, said) = when (action.lowercase()) {
            "pause", "stop" -> android.view.KeyEvent.KEYCODE_MEDIA_PAUSE to "Music pause kar diya."
            "play", "resume" -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY to "Music chalu kar diya."
            "next" -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT to "Agla gaana."
            "previous", "prev" -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS to "Pichla gaana."
            else -> return "Error: music_control ka action samajh nahi aaya: $action"
        }
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
        return said
    }

    // ---- Flashlight -------------------------------------------------------

    private fun flashlight(on: Boolean): String {
        val cameras = context.getSystemService(CameraManager::class.java)
        val id = cameras.cameraIdList.firstOrNull {
            cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return "Error: is phone mein flashlight nahi mili"
        cameras.setTorchMode(id, on)
        return if (on) say("Flashlight on kar di", "Flashlight on.") else say("Flashlight band kar di", "Flashlight off.")
    }

    private companion object {
        fun prop(type: String, description: String) = JSONObject().put("type", type).put("description", description)

        fun schema(required: List<String>, vararg props: Pair<String, JSONObject>) = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().apply { props.forEach { put(it.first, it.second) } })
            .put("required", JSONArray(required))
    }
}
