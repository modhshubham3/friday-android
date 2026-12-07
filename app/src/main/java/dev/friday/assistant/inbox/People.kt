package dev.friday.assistant.inbox

import android.content.Context
import dev.friday.assistant.Settings
import org.json.JSONObject

/** The people who matter to the user ("Gauri: wife"). Matched by name with punctuation, emoji and case ignored, so "❤️Gauri❤️" is Gauri. */
object People {
    data class Person(val name: String, val relation: String, val ignore: Boolean = false)

    @Volatile private var loaded: Map<String, Person> = emptyMap()

    fun attach(context: Context) {
        loaded = parse(Settings(context.applicationContext).peopleJson)
    }

    private fun parse(json: String): Map<String, Person> = runCatching {
        val o = JSONObject(json)
        o.keys().asSequence().associateWith { k -> o.getJSONObject(k).let { Person(it.optString("name"), it.optString("relation"), it.optBoolean("ignore", false)) } }
    }.getOrDefault(emptyMap())

    fun key(name: String) = name.lowercase().filter { it.isLetterOrDigit() }

    fun set(context: Context, name: String, relation: String, ignore: Boolean = false) {
        val settings = Settings(context.applicationContext)
        val o = runCatching { JSONObject(settings.peopleJson) }.getOrDefault(JSONObject())
        o.put(key(name), JSONObject().put("name", name.trim()).put("relation", relation.trim()).put("ignore", ignore))
        settings.peopleJson = o.toString()
        attach(context)
    }

    fun remove(context: Context, name: String): Boolean {
        val settings = Settings(context.applicationContext)
        val o = runCatching { JSONObject(settings.peopleJson) }.getOrDefault(JSONObject())
        val had = o.remove(key(name)) != null
        settings.peopleJson = o.toString()
        attach(context)
        return had
    }

    fun find(sender: String): Person? {
        val k = key(sender)
        if (k.length < 2) return null
        return loaded.entries.firstOrNull { (pk, _) -> pk.length >= 2 && (k == pk || k.contains(pk) || pk.contains(k)) }?.value
    }
}
