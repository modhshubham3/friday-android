package dev.friday.assistant.tools

import dev.friday.assistant.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Friday's window into the Watchlist app (https://github.com/modhshubham3/watchlist): she reads the user's list
 * through the app's own sync API, works out what to watch next, and changes titles the same way the app does.
 *
 * The list is one JSON object per title, keyed by id, merged per title by its `t` timestamp (newest wins), so a change
 * made here and one made in the app meet without overwriting each other.
 */
class WatchlistApp(private val settings: Settings) {
    class Item(val raw: JSONObject) {
        val id: String get() = raw.getString("id")
        val title: String get() = raw.optString("title")
        val type: String get() = raw.optString("type", "Movie")
        val status: String get() = raw.optString("status", "To Watch")
        val priority: String get() = raw.optString("priority", "Medium")
        val stars: Int get() = raw.optInt("rating", 0)
        private val r: JSONObject? get() = raw.optJSONObject("r")
        val score: Int? get() = r?.takeIf { it.has("score") }?.optInt("score")
        val imdb: Double? get() = r?.takeIf { it.has("imdb") }?.optDouble("imdb")
        val rt: Int? get() = r?.takeIf { it.has("rt") }?.optInt("rt")
        val mc: Int? get() = r?.takeIf { it.has("mc") }?.optInt("mc")
        val match: String? get() = r?.optString("match")?.takeIf { it.isNotBlank() }
    }

    val configured: Boolean get() = settings.watchlistCode.length >= 20

    private fun endpoint() = "${settings.watchlistUrl}/api/sync?key=${settings.watchlistCode}"

    /** Every title still on the list, deletes left out. */
    suspend fun load(): Result<List<Item>> {
        if (!configured) return Result.failure(IllegalStateException("not set up"))
        return request("GET", null).mapCatching { body ->
            val items = JSONObject(body).optJSONObject("items") ?: JSONObject()
            items.keys().asSequence().mapNotNull { k -> items.optJSONObject(k) }
                .filter { !it.optBoolean("del", false) && it.optString("title").isNotBlank() }
                .map { Item(it) }.toList()
        }
    }

    // ---- reading -----------------------------------------------------------------------------------

    /** Facts for the model to analyse, not a finished sentence. */
    suspend fun summary(): String {
        val list = load().getOrElse { return failure(it) }
        if (list.isEmpty()) return "Watchlist khaali hai."
        val toWatch = list.filter { it.status == "To Watch" }
        val watching = list.filter { it.status == "Watching" }
        val watched = list.filter { it.status == "Watched" }
        val rated = toWatch.filter { it.score != null }
        val high = toWatch.filter { it.priority == "High" }
        return buildString {
            append("WATCHLIST: ${list.size} titles. Dekhni baaki ${toWatch.size}, abhi dekh rahe ${watching.size}, dekh chuke ${watched.size} ")
            append("(${watched.size * 100 / list.size}%). ")
            if (watching.isNotEmpty()) append("Chal rahi: ${watching.take(4).joinToString { it.title }}. ")
            if (high.isNotEmpty()) append("High priority baaki: ${high.take(5).joinToString { it.title }}. ")
            append("${rated.size} baaki titles ki critic rating mili hui hai")
            if (rated.size < toWatch.size) append(", ${toWatch.size - rated.size} ki nahi (app mein Ratings dabao)")
            append(". ")
            append(topLine(toWatch, 3))
        }
    }

    suspend fun topPicks(limit: Int): String {
        val list = load().getOrElse { return failure(it) }
        val toWatch = list.filter { it.status == "To Watch" }
        if (toWatch.none { it.score != null }) return "Dekhni baaki ${toWatch.size} titles hain par kisi ki critic rating nahi mili. User se kaho Watchlist app mein Ratings dabaye."
        return topLine(toWatch, limit.coerceIn(1, 10))
    }

    suspend fun search(query: String): String {
        val list = load().getOrElse { return failure(it) }
        val hits = find(list, query)
        if (hits.isEmpty()) return "'$query' Watchlist mein nahi mila."
        return hits.take(6).joinToString("; ") { describe(it) }
    }

    private fun topLine(toWatch: List<Item>, n: Int): String {
        val best = toWatch.filter { it.score != null }.sortedByDescending { it.score }.take(n)
        if (best.isEmpty()) return ""
        return "Sabse upar (dekhni baaki): " + best.joinToString("; ") { describe(it) } + "."
    }

    private fun describe(i: Item): String {
        val bits = mutableListOf<String>()
        i.imdb?.let { bits += "IMDb $it" }
        i.rt?.let { bits += "RT $it%" }
        i.mc?.let { bits += "MC $it" }
        i.score?.let { bits += "score $it" }
        val state = if (i.status == "To Watch") "" else " [${i.status}]"
        return "${i.title}$state" + if (bits.isEmpty()) "" else " (${bits.joinToString(", ")})"
    }

    // ---- changing ----------------------------------------------------------------------------------

    /** A new title on the list. The app looks up its ratings the next time it fetches them. */
    suspend fun add(title: String, type: String, priority: String): String {
        val name = title.trim()
        if (name.isEmpty()) return "Error: kaunsi title add karni hai, ye nahi bataya"
        val list = load().getOrElse { return failure(it) }
        norm(name).let { n -> list.firstOrNull { norm(it.title) == n } }?.let {
            return "${it.title} pehle se list mein hai (${it.status})."
        }
        val now = System.currentTimeMillis()
        val id = "f_" + java.lang.Long.toString(now, 36) + java.lang.Long.toString((Math.random() * 46656).toLong(), 36)
        val item = JSONObject()
            .put("id", id).put("t", now).put("title", name.take(120))
            .put("type", TYPES.firstOrNull { it.equals(type, true) } ?: "Movie")
            .put("priority", PRIORITIES.firstOrNull { it.equals(priority, true) } ?: "Medium")
            .put("status", "To Watch").put("tags", org.json.JSONArray()).put("rating", 0).put("notes", "").put("added", now)
        return save(item) { "${name.take(120)} watchlist mein add kar di." }
    }

    /** [status] is "To Watch", "Watching" or "Watched". */
    suspend fun setStatus(title: String, status: String): String {
        val want = STATUSES.firstOrNull { it.equals(status, true) } ?: return "Error: status To Watch, Watching ya Watched hona chahiye"
        val item = pick(title) ?: return lastPickMessage
        if (item.status == want) return "${item.title} pehle se $want hai."
        val raw = JSONObject(item.raw.toString()).put("status", want).put("t", System.currentTimeMillis())
        if (want == "Watched") raw.put("watched", System.currentTimeMillis()) else raw.remove("watched")
        return save(raw) { "${item.title} ab $want hai." }
    }

    suspend fun rate(title: String, stars: Int): String {
        if (stars !in 0..5) return "Error: rating 0 se 5 stars ke beech honi chahiye"
        val item = pick(title) ?: return lastPickMessage
        val raw = JSONObject(item.raw.toString()).put("rating", stars).put("t", System.currentTimeMillis())
        return save(raw) { "${item.title} ko $stars star de diye." }
    }

    @Volatile private var lastPickMessage = ""

    /** One title for these words, or null with [lastPickMessage] saying why (none found, or which of several). */
    private suspend fun pick(words: String): Item? {
        if (words.isBlank()) { lastPickMessage = "Error: kaunsi title, ye nahi bataya"; return null }
        val list = load().getOrElse { lastPickMessage = failure(it); return null }
        val hits = find(list, words)
        return when {
            hits.isEmpty() -> { lastPickMessage = "'$words' Watchlist mein nahi mila. Pehle add karni hai?"; null }
            hits.size == 1 -> hits[0]
            else -> {
                lastPickMessage = "User se poochho kaunsi: ${hits.take(5).joinToString(" / ") { it.title }}"
                null
            }
        }
    }

    /** Exact title first; otherwise every title that contains all the words. */
    private fun find(list: List<Item>, words: String): List<Item> {
        val q = norm(words)
        if (q.isEmpty()) return emptyList()
        list.filter { norm(it.title) == q }.let { if (it.isNotEmpty()) return it }
        val parts = q.split(' ').filter { it.isNotEmpty() }
        return list.filter { i -> val t = norm(i.title); parts.all { t.contains(it) } }
    }

    private fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9\\u0900-\\u097F ]+"), " ").replace(Regex("\\s+"), " ").trim()

    /**
     * Sends one title and says it is done only if the server's merged copy shows it: a write that lost to a newer
     * edit elsewhere, or never arrived, is reported as such.
     */
    private suspend fun save(item: JSONObject, ok: () -> String): String {
        val body = JSONObject().put("items", JSONObject().put(item.getString("id"), item)).toString()
        val answer = request("PUT", body).getOrElse { return failure(it) }
        val back = runCatching { JSONObject(answer).getJSONObject("items").optJSONObject(item.getString("id")) }.getOrNull()
        val confirmed = back != null && back.optLong("t") >= item.optLong("t") &&
            back.optString("status") == item.optString("status") && back.optInt("rating") == item.optInt("rating")
        return if (confirmed) ok() else "Server ne ye badlaav confirm nahi kiya. User ko bolo Watchlist app mein ek baar check kar le."
    }

    private fun failure(e: Throwable) = when {
        !configured -> "Watchlist abhi jodi nahi gayi. User ko bolo Friday ki Settings mein Watchlist sync code daale (Watchlist app, Sync mein milta hai)."
        else -> "Error: Watchlist tak pahunch nahi paayi (${e.message ?: e.javaClass.simpleName})"
    }

    private suspend fun request(method: String, body: String?): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = URL(endpoint()).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = 8_000
                conn.readTimeout = 15_000
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code in 200..299) Result.success(text)
                else Result.failure(Exception(runCatching { JSONObject(text).getString("error") }.getOrNull() ?: "HTTP $code"))
            } finally {
                conn.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private companion object {
        val TYPES = listOf("Movie", "Series", "Special", "Documentary", "Game")
        val PRIORITIES = listOf("High", "Medium", "Low")
        val STATUSES = listOf("To Watch", "Watching", "Watched")
    }
}
