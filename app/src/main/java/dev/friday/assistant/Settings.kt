package dev.friday.assistant

import android.content.Context
import org.json.JSONObject

/** A contact the user picked once, so the same words next time go straight to them. */
data class SavedContact(val name: String, val number: String)

/**
 * API keys and model names, entered once inside the app.
 * Stored in the app's private SharedPreferences, so the APK itself holds no keys.
 */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("friday", Context.MODE_PRIVATE)

    var geminiKey: String
        get() = prefs.getString("gemini_key", "").orEmpty()
        set(v) = prefs.edit().putString("gemini_key", v.trim()).apply()

    /**
     * Comma-separated Gemini models, tried in order. The free tier often answers
     * 503 (busy) or 429 (quota used up) for one model while another works.
     */
    var geminiModel: String
        get() = prefs.getString("gemini_model", null)
            ?.takeUnless { it in RETIRED_DEFAULTS }
            ?: DEFAULT_GEMINI_MODELS
        set(v) = prefs.edit().putString("gemini_model", v.trim()).apply()

    val geminiModels: List<String>
        get() = geminiModel.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    var groqKey: String
        get() = prefs.getString("groq_key", "").orEmpty()
        set(v) = prefs.edit().putString("groq_key", v.trim()).apply()

    /** Extra OpenAI-style providers, one per line: name, chat-completions URL, model, key (comma separated). */
    var extraProviders: String
        get() = prefs.getString("extra_providers", "").orEmpty()
        set(v) = prefs.edit().putString("extra_providers", v.trim()).apply()

    /** Key for Tavily, a web search made for assistants (free: 1000 searches a month), used when Gemini's own search is out of quota. */
    var tavilyKey: String
        get() = prefs.getString("tavily_key", "").orEmpty()
        set(v) = prefs.edit().putString("tavily_key", v.trim()).apply()

    /** Pairing code from the studio bot (/friday in Telegram): "friday-pair:<topic>:<secret>". Lets Friday read the channels' numbers and send safe commands. */
    var studioPair: String
        get() = prefs.getString("studio_pair", "").orEmpty()
        set(v) = prefs.edit().putString("studio_pair", v.trim()).apply()

    var groqModel: String
        get() = prefs.getString("groq_model", null) ?: "llama-3.3-70b-versatile"
        set(v) = prefs.edit().putString("groq_model", v.trim()).apply()

    /** The Clock app used for alarms; null means ask. */
    var alarmPackage: String?
        get() = prefs.getString("alarm_pkg", null)
        set(v) = prefs.edit().apply { if (v == null) remove("alarm_pkg") else putString("alarm_pkg", v) }.apply()

    /** [key] is the spoken name with punctuation and doubled letters removed, so "Gauri" and "gauri" share an entry. */
    fun savedContact(key: String): SavedContact? = runCatching {
        JSONObject(prefs.getString("contact_choices", "{}")).optJSONObject(key)
            ?.let { SavedContact(it.getString("name"), it.getString("number")) }
    }.getOrNull()

    fun saveContact(key: String, contact: SavedContact) {
        val all = runCatching { JSONObject(prefs.getString("contact_choices", "{}")) }.getOrDefault(JSONObject())
        all.put(key, JSONObject().put("name", contact.name).put("number", contact.number))
        prefs.edit().putString("contact_choices", all.toString()).apply()
    }

    val savedContactCount: Int
        get() = runCatching { JSONObject(prefs.getString("contact_choices", "{}")).length() }.getOrDefault(0)

    fun clearSavedContacts() = prefs.edit().remove("contact_choices").apply()

    /** True from "Chalu karo" until the user turns Hey Friday off, so opening the app can bring it back after the system stopped it. */
    var voiceWanted: Boolean
        get() = prefs.getBoolean("voice_wanted", false)
        set(v) = prefs.edit().putBoolean("voice_wanted", v).apply()

    /** The text-to-speech voice picked in "Awaaz chuno"; null means the best English one available. */
    var voiceName: String?
        get() = prefs.getString("voice_name", null)
        set(v) = prefs.edit().apply { if (v == null) remove("voice_name") else putString("voice_name", v) }.apply()

    /** Spoken replies in English (the film's Friday) instead of Hinglish read by an English voice. */
    var speakEnglish: Boolean
        get() = prefs.getBoolean("speak_english", true)
        set(v) = prefs.edit().putBoolean("speak_english", v).apply()

    /** After the wake word Friday says a short "Yes, boss?" instead of only beeping. */
    var speakAck: Boolean
        get() = prefs.getBoolean("speak_ack", true)
        set(v) = prefs.edit().putBoolean("speak_ack", v).apply()

    /** What the speech engine listens for: "en-IN", "hi-IN", "gu-IN", or "auto" (tries all three, if the phone supports it). */
    var listenLanguage: String
        get() = prefs.getString("listen_language", null) ?: "en-IN"
        set(v) = prefs.edit().putString("listen_language", v).apply()

    // ---- Inbox, drive mode and the evening summary ----

    /** Asleep, only "Friday wake up" is heard: a cough or a firecracker cannot wake her. Awake, "Friday" alone does. */
    var asleep: Boolean
        get() = prefs.getBoolean("asleep", false)
        set(v) = prefs.edit().putBoolean("asleep", v).apply()

    /** The master switch. Off, Friday does nothing at all: no listening, no reading out, no alerts, no tools, no starting by itself. */
    var master: Boolean
        get() = prefs.getBoolean("master", true)
        set(v) = prefs.edit().putBoolean("master", v).apply()

    /** People who matter, as {"gauri": {"name": "Gauri", "relation": "wife"}}: their messages are always passed on. */
    var peopleJson: String
        get() = prefs.getString("people", "{}").orEmpty()
        set(v) = prefs.edit().putString("people", v).apply()

    /** Hours when Friday sleeps by herself (the office), "HH:mm". Blank means never. Only "Friday wake up" wakes her inside it. */
    var quietFrom: String
        get() = prefs.getString("quiet_from", "").orEmpty()
        set(v) = prefs.edit().putString("quiet_from", v.trim()).apply()
    var quietTo: String
        get() = prefs.getString("quiet_to", "").orEmpty()
        set(v) = prefs.edit().putString("quiet_to", v.trim()).apply()

    /** When the morning briefing comes, "HH:mm". Blank means no briefing. */
    var briefTime: String
        get() = prefs.getString("brief_time", "07:30").orEmpty()
        set(v) = prefs.edit().putString("brief_time", v.trim()).apply()

    /** With two WhatsApps (an app clone): true picks the clone ("WhatsApp 1") when Android asks which one to open. */
    var whatsappClone: Boolean
        get() = prefs.getBoolean("whatsapp_clone", false)
        set(v) = prefs.edit().putBoolean("whatsapp_clone", v).apply()

    var askedCalendar: Boolean
        get() = prefs.getBoolean("asked_calendar", false)
        set(v) = prefs.edit().putBoolean("asked_calendar", v).apply()

    /** Extra times in the day for the summary, besides the evening one, "HH:mm,HH:mm". They stay quiet when nothing new matters. */
    var digestExtra: String
        get() = prefs.getString("digest_extra", "13:00,18:00").orEmpty()
        set(v) = prefs.edit().putString("digest_extra", v.trim()).apply()

    /** While on, important messages are read out as they arrive. */
    var driveMode: Boolean
        get() = prefs.getBoolean("drive_mode", false)
        set(v) = prefs.edit().putBoolean("drive_mode", v).apply()

    /** When message words may be read aloud: "auto" (only to earbuds, headset or car), "always" or "never". */
    var contentMode: String
        get() = prefs.getString("content_mode", null) ?: "auto"
        set(v) = prefs.edit().putString("content_mode", v).apply()

    var digestHour: Int
        get() = prefs.getInt("digest_hour", 21)
        set(v) = prefs.edit().putInt("digest_hour", v).apply()

    var digestMinute: Int
        get() = prefs.getInt("digest_minute", 30)
        set(v) = prefs.edit().putInt("digest_minute", v).apply()

    /** Let a model write the evening summary from short snippets (one request a day), instead of the plain local one. */
    var digestAi: Boolean
        get() = prefs.getBoolean("digest_ai", true)
        set(v) = prefs.edit().putBoolean("digest_ai", v).apply()

    /** Bluetooth addresses of the devices that mean "I am driving". */
    var carDevices: Set<String>
        get() = prefs.getStringSet("car_devices", emptySet()) ?: emptySet()
        set(v) = prefs.edit().putStringSet("car_devices", v).apply()

    var themeId: String
        get() = prefs.getString("theme", null) ?: "classic"
        set(v) = prefs.edit().putString("theme", v).apply()

    var lookId: String
        get() = prefs.getString("look", null) ?: "std"
        set(v) = prefs.edit().putString("look", v).apply()

    var sizeId: String
        get() = prefs.getString("size", null) ?: "m"
        set(v) = prefs.edit().putString("size", v).apply()

    private companion object {
        const val DEFAULT_GEMINI_MODELS =
            "gemini-3.5-flash,gemini-3.1-flash-lite,gemini-3.5-flash-lite,gemini-flash-lite-latest,gemini-flash-latest"

        /** Earlier single-model defaults; a phone that saved one moves to the list above. */
        val RETIRED_DEFAULTS = setOf("gemini-2.5-flash", "gemini-3.8-flash")
    }
}
