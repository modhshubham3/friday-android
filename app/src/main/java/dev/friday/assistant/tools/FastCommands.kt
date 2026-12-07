package dev.friday.assistant.tools

import dev.friday.assistant.llm.ToolCall
import org.json.JSONObject

/**
 * Plain commands the phone can recognise by itself, so they run at once instead of waiting for a model
 * to read them. Anything not clearly one of these returns null and goes to the model as usual, so this
 * only ever has to be right about the easy cases. Words are listed in English, Hinglish, Hindi and Gujarati
 * because the speech engine writes in whichever script matches the language it was set to listen for.
 */
object FastCommands {
    private val TORCH = setOf(
        "torch", "flashlight", "flash",
        "टॉर्च", "टार्च", "टोर्च", "फ्लैशलाइट", "फ्लैश",
        "ટોર્ચ", "ટૉર્ચ", "ફ્લેશલાઇટ", "ફ્લેશ",
    )
    private val ON = setOf(
        "on", "chalu", "jalao", "jala", "start", "kholo", "enable",
        "ऑन", "ओन", "चालू", "जलाओ", "जला", "जलाएं", "शुरू", "खोलो",
        "ઓન", "ચાલુ", "શરૂ", "પ્રગટાવો",
    )
    private val OFF = setOf(
        "off", "band", "bandh", "bujha", "bujhao", "stop", "disable",
        "ऑफ", "ओफ", "बंद", "बन्द", "बुझाओ", "बुझा", "बुझाएं",
        "ઓફ", "બંધ", "બુઝાવો",
    )

    /** What the speech engine tends to write for the words that matter here (seen in the voice log). */
    private val HEARD_AS = mapOf("clash" to "flash", "flush" to "flash", "flesh" to "flash")

    private val CALL_WORDS = setOf("call", "phone", "dial", "कॉल", "कोल", "फोन", "फ़ोन", "डायल", "કૉલ", "કોલ", "ફોન", "ડાયલ")
    private val FILLER = setOf(
        "call", "phone", "dial", "karo", "kar", "do", "de", "dena", "ko", "to", "ka", "ki", "lagao", "laga",
        "please", "pls", "mujhe", "mera", "meri", "hey", "friday", "the", "a", "me", "can", "you", "could",
        "make", "give", "zara", "jara", "ek", "abhi", "now", "hello",
        "कॉल", "कोल", "फोन", "फ़ोन", "डायल", "करो", "कर", "दो", "दे", "को", "का", "की", "लगाओ", "लगा", "प्लीज", "मुझे",
        "કૉલ", "કોલ", "ફોન", "ડાયલ", "કરો", "કર", "ને", "મને", "લગાવો", "લગાવ",
    )
    private val NOT_A_CALL = setOf(
        "history", "log", "logs", "record", "recording", "kaise", "kya", "kyun", "kab",
        "why", "how", "what", "when", "missed", "block",
    )

    private val MESSAGE_WORDS = setOf("message", "messages", "msg", "mail", "mails", "email", "emails", "whatsapp", "gmail", "notifications")
    private val ASK_WORDS = setOf("read", "padho", "padh", "sunao", "batao", "bolo", "kya", "new", "naya", "nayi", "aaya", "aayi", "check", "any", "tell", "missed")
    private val NOT_A_READ = setOf("send", "bhejo", "reply", "likho", "write", "jawab", "forward", "delete", "mark", "from", "ka", "ki")

    private val REPLY_START = Regex(
        "(?is)^\\s*(?:please\\s+|plz\\s+|ok\\s+)?(?:reply|jawab|send|bhejo|bhej do)\\b[\\s,:-]*" +
            "(?:karo|kar do|de do|bolo|likho|ki|ke|that|saying|him|her|them|it)?[\\s,:-]*(.*)$",
    )
    private val TO_SOMEONE = Regex("(?is)^(.+?)\\s+(?:to|ko)\\s+([A-Za-z][A-Za-z ]{0,30})$")
    private val NOT_A_REPLY = setOf("message", "messages", "mail", "email", "sms", "photo", "location", "money", "file")

    /**
     * "Reply ok", "send hi to Gauri", "reply de do": answers the message just read out. The words are kept exactly as
     * said (or asked for when missing), because a model asked to fill a gap tends to make something up.
     */
    private fun reply(text: String): ToolCall? {
        var body = REPLY_START.find(text)?.groupValues?.get(1)?.trim() ?: return null
        val first = body.lowercase().split(Regex("\\s+")).firstOrNull().orEmpty()
        if (first in NOT_A_REPLY || body.split(Regex("\\s+")).size > 25) return null
        var to = ""
        TO_SOMEONE.find(body)?.let {
            body = it.groupValues[1].trim()
            to = it.groupValues[2].trim()
        }
        return ToolCall("fast-reply", "reply_message", JSONObject().put("text", body).put("to", to))
    }

    fun match(text: String): ToolCall? {
        reply(text)?.let { return it }
        // \p{M} keeps the vowel signs that Hindi and Gujarati words are built from; without it they split in pieces.
        val words = text.lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }
            .map { HEARD_AS[it] ?: it }
        ignorePerson(words)?.let { return it }
        whatsappCall(words)?.let { return it } // a few words longer than the others: "me office ko whatsapp par call karo"
        if (words.isEmpty() || words.size > 6) return null
        if (("kaun" in words || "kon" in words || "who" in words || "kaunsa" in words) && words.any { it in setOf("call", "phone", "calling") } &&
            words.none { it in setOf("lagao", "karo", "kar", "laga") } || ("who" in words && "calling" in words)
        ) return ToolCall("fast-who", "who_calling", JSONObject())
        return torch(words) ?: music(words) ?: song(words) ?: call(words) ?: inbox(words) ?: digest(words) ?: drive(words)
    }

    /** "Kya aaya?", "messages padho", "any new mail": read out what is new and matters. */
    private fun inbox(words: List<String>): ToolCall? {
        val asksWhatCame = words.size <= 5 && words.any { it in setOf("aaya", "aayi", "miss", "missed") } &&
            words.any { it in setOf("kya", "what", "koi") }
        val readsMessages = words.any { it in MESSAGE_WORDS } && words.any { it in ASK_WORDS } && words.none { it in NOT_A_READ }
        if (!(asksWhatCame || readsMessages) || words.size > 7) return null
        return ToolCall("fast-inbox", "read_messages", JSONObject())
    }

    private fun digest(words: List<String>): ToolCall? =
        if ("digest" in words || ("summary" in words && words.any { it in setOf("aaj", "today", "din") })) {
            ToolCall("fast-digest", "digest", JSONObject())
        } else {
            null
        }

    private fun drive(words: List<String>): ToolCall? {
        if ("drive" !in words || "mode" !in words) return null
        val on = words.any { it in ON }
        val off = words.any { it in OFF }
        if (on == off) return null
        return ToolCall("fast-drive", "drive_mode", JSONObject().put("on", on))
    }

    /** "Pause", "next", "gaana band karo", "music play": the transport keys, no model needed. A song name is not handled here. */
    private fun music(words: List<String>): ToolCall? {
        val about = words.any { it in setOf("music", "gaana", "gana", "song", "songs", "gaane") }
        val action = when {
            "pause" in words || (about && words.any { it in setOf("band", "stop", "ruko", "roko", "ruk") }) -> "pause"
            words.any { it in setOf("next", "agla", "skip") } && words.size <= 3 -> "next"
            words.any { it in setOf("previous", "pichla", "prev") } && words.size <= 3 -> "previous"
            about && words.any { it in setOf("play", "chalu", "shuru", "bajao", "chalao") } && words.size <= 4 -> "play"
            else -> return null
        }
        return ToolCall("fast-music", "music_control", JSONObject().put("action", action))
    }

    /** "Play Kesariya", "Kesariya bajao", "Arijit ka gaana chalao": the words left after the play word are the song. */
    private fun song(words: List<String>): ToolCall? {
        val verbs = setOf("play", "bajao", "chalao", "baja", "chala", "lagao")
        if (words.none { it in verbs }) return null
        val skip = verbs + setOf("karo", "kar", "do", "de", "ka", "ki", "ko", "gaana", "gana", "song", "music", "mera", "mere", "koi", "ek", "please", "the", "a", "plz")
        val rest = words.filter { it !in skip }
        if (rest.isEmpty() || rest.size > 4) return null
        if (rest.any { w -> w.any { it.code > 127 } }) return null // Hindi script: the model turns it into letters
        return ToolCall("fast-song", "play_song", JSONObject().put("song", rest.joinToString(" ")))
    }

    /** "Snapchat open karo", "open Instagram", "YouTube kholo". The words left after the open word are the app. */
    private fun openApp(words: List<String>): ToolCall? {
        val verbs = setOf("open", "kholo", "khol", "launch", "start", "chalu", "kholna")
        if (words.none { it in verbs }) return null
        val skip = verbs + FILLER + setOf("app", "application", "par", "pe", "ko", "me", "mein", "jao", "ja", "the", "a", "my")
        val rest = words.filter { it !in skip }
        if (rest.isEmpty() || rest.size > 3) return null
        if (rest.any { w -> w.any { it.code > 127 } }) return null
        return ToolCall("fast-openapp", "open_app", JSONObject().put("name", rest.joinToString(" ")))
    }

    /** "Office ko WhatsApp pe call karo", "Gauri ko whatsapp video call": a call made through WhatsApp, not the phone line. */
    private fun whatsappCall(words: List<String>): ToolCall? {
        val wa = setOf("whatsapp", "whatsap", "whstapp", "whtsapp", "watsapp", "whatsup", "वाट्सएप", "व्हाट्सएप")
        if (words.none { it in wa } || words.none { it in CALL_WORDS }) return null
        val video = "video" in words
        val skip = FILLER + wa + setOf("pe", "par", "se", "on", "via", "video", "voice", "ke", "through", "by", "ye", "karna", "mein", "me")
        val rest = words.filter { it !in skip }
        if (rest.isEmpty() || rest.size > 3) return null
        return ToolCall("fast-wacall", "whatsapp_call", JSONObject().put("name", rest.joinToString(" ")).put("video", video))
    }

    /** "Gauri ko ignore karo", "Gauri ke messages mat batao": the user reads them anyway. */
    private fun ignorePerson(words: List<String>): ToolCall? {
        val ignores = "ignore" in words || ("mat" in words && words.any { it in setOf("batao", "padho", "bolo", "dikhao") })
        if (!ignores || words.none { it in setOf("message", "messages", "msg", "ko", "ke", "ka", "ki", "ignore") }) return null
        val skip = setOf("ignore", "karo", "kar", "do", "de", "ko", "ke", "ka", "ki", "message", "messages", "msg", "mat", "batao", "padho", "bolo", "dikhao", "ye", "uske", "iske", "please", "friday", "whatsapp", "mail")
        val rest = words.filter { it !in skip }
        if (rest.isEmpty() || rest.size > 2) return null
        return ToolCall("fast-ignore", "set_person", JSONObject().put("name", rest.joinToString(" ")).put("ignore", true))
    }

    private fun torch(words: List<String>): ToolCall? {
        if (words.none { it in TORCH }) return null
        val on = words.any { it in ON }
        // "flash off" comes through as "clash of", so "of" counts as "off" once the subject is clearly the torch.
        val off = words.any { it in OFF } || "of" in words
        if (on == off) return null // neither, or both: not clear enough to act on
        return ToolCall("fast-torch", "flashlight", JSONObject().put("on", on))
    }

    private fun call(words: List<String>): ToolCall? {
        if (words.none { it in CALL_WORDS } || words.any { it in NOT_A_CALL }) return null
        val rest = words.filter { it !in FILLER }
        if (rest.isEmpty() || rest.size > 3) return null
        // A name in Hindi or Gujarati script cannot be matched to contacts saved in English letters;
        // the model turns it into the right spelling, so leave it to the model.
        if (rest.any { word -> word.any { it.code > 127 } }) return null
        val digits = rest.joinToString("")
        val target = if (digits.all { it.isDigit() } && digits.length >= 5) digits else rest.joinToString(" ")
        return ToolCall("fast-call", "make_call", JSONObject().put("name_or_number", target))
    }
}
