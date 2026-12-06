package dev.friday.assistant.tools

import dev.friday.assistant.llm.postJson
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The studio: the user's YouTube and Instagram channels, run by a bot on their laptop (see publisher/studio_bot.py in kahani-reels).
 * The phone and the bot meet on ntfy.sh topics named in the pairing code the bot shows with /friday ("friday-pair:topic:secret"):
 *  - <topic>-status : the bot publishes counts and real YouTube numbers every ~2 minutes (nothing secret in it),
 *  - <topic>-cmd    : the phone posts a command signed with the secret; the bot only runs commands from its own safe list
 *                     (never an upload), and answers on <topic>-ack. The command's own output appears in the user's Telegram.
 */
object Studio {
    private const val HOST = "https://ntfy.sh"

    /** "friday-pair:<topic>:<secret>" -> topic to secret, or null when the code is not in that shape. */
    fun parse(pair: String): Pair<String, String>? {
        val p = pair.trim().split(":")
        return if (p.size == 3 && p[0] == "friday-pair" && p[1].isNotEmpty() && p[2].isNotEmpty()) p[1] to p[2] else null
    }

    private const val NOT_PAIRED = "Error: studio abhi jura nahi hai. User ko bolo: laptop bot mein /friday bhejo, jo line aaye wo Friday ke Settings mein 'Studio pairing code' mein paste kare"

    private suspend fun get(url: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8_000
                conn.readTimeout = 15_000
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code in 200..299) Result.success(text) else Result.failure(IllegalStateException("HTTP $code"))
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** The newest "message" line of an ntfy poll answer (one JSON object per line), or null. */
    private fun lastMessage(raw: String): String? =
        raw.lines().mapNotNull { line ->
            runCatching { JSONObject(line) }.getOrNull()?.takeIf { it.optString("event") == "message" }?.optString("message")
        }.lastOrNull()

    /** Everything the bot last published, as plain lines for the model to analyse. */
    suspend fun status(pair: String): String {
        val (topic, _) = parse(pair) ?: return NOT_PAIRED
        val raw = get("$HOST/$topic-status/json?poll=1&since=24h").getOrElse { return "Error: studio tak nahi pahunch paya (${it.message})" }
        val msg = lastMessage(raw) ?: return "Error: bot ne abhi tak kuch nahi bheja. Laptop band hoga ya bot chal nahi raha"
        val o = runCatching { JSONObject(msg) }.getOrNull() ?: return "Error: bot ka status samajh nahi aaya"
        val ageMin = (System.currentTimeMillis() / 1000 - o.optLong("ts")) / 60
        val out = StringBuilder()
        out.append("Studio status, bot ne ${o.optString("at")} par bheja (${ageMin} minute pehle)")
        if (ageMin > 15) out.append(" - PURANA hai, laptop ya bot band ho sakta hai")
        out.append(".\nYouTube uploads by week:")
        o.optJSONObject("weeks")?.let { w -> w.keys().asSequence().sorted().forEach { k -> w.optJSONObject(k)?.let { out.append("\n- ${it.optString("name")}: ${it.optInt("yt")}/${it.optInt("total")}") } } }
        out.append("\nInstagram (jo YouTube par gaye unme se):")
        o.optJSONObject("ig")?.let { ig -> ig.keys().asSequence().forEach { k -> ig.optJSONObject(k)?.let { out.append("\n- $k: YouTube ${it.optInt("yt")}, Instagram ${it.optInt("ig")}, Instagram par baaki ${it.optInt("left")}") } } }
        out.append("\nAuto Instagram: ${if (o.optBoolean("auto_ig")) "ON" else "OFF"}; bot busy: ${o.optBoolean("busy")}")
        val stats = o.optJSONObject("stats")
        if (stats == null || stats.length() == 0) {
            out.append("\nAssli YouTube views abhi nahi aaye (bot ne stats nahi nikale, channel sign-in ya 3 ghante ka intezaar).")
        } else {
            out.append("\nAssli YouTube numbers (${o.optString("stats_at")}):")
            stats.keys().asSequence().forEach { ch ->
                val s = stats.optJSONObject(ch) ?: return@forEach
                out.append("\n- $ch: ${s.optInt("public")} public, ${s.optInt("views")} views, average ${s.optDouble("avg_views")} per video, ${s.optInt("zero_view_public")} public videos par 0 views, ${s.optInt("comments")} comments")
                val top = s.optJSONArray("top")
                if (top != null) for (i in 0 until top.length()) top.optJSONObject(i)?.let { out.append("\n    top: ${it.optString("title")} (${it.optInt("views")} views)") }
            }
        }
        val report = o.optString("report")
        if (report.isNotBlank()) out.append("\nBot ka apna analysis (rules se bana, model se nahi):\n").append(report)
        return out.toString()
    }

    private fun hmacHex(secret: String, text: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /** Sends one signed command and waits a few seconds for the bot's yes/no. The bot refuses anything not on its safe list. */
    suspend fun command(pair: String, command: String): String {
        val (topic, secret) = parse(pair) ?: return NOT_PAIRED
        val cmd = command.trim().removePrefix("/")
        if (cmd.isEmpty()) return "Error: kaunsa command bhejna hai, ye nahi bataya"
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        val ts = System.currentTimeMillis() / 1000
        val body = JSONObject().put("id", id).put("ts", ts).put("cmd", cmd).put("sig", hmacHex(secret, "$id|$ts|$cmd"))
        postJson("$HOST/$topic-cmd", emptyMap(), body.toString()).getOrElse { return "Error: command bheja nahi ja saka (${it.message})" }
        repeat(6) {
            delay(2_500)
            val raw = get("$HOST/$topic-ack/json?poll=1&since=2m").getOrNull() ?: return@repeat
            raw.lines().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.filter { it.optString("event") == "message" }.forEach { ev ->
                val ack = runCatching { JSONObject(ev.optString("message")) }.getOrNull() ?: return@forEach
                if (ack.optString("id") == id) {
                    return if (ack.optBoolean("ok")) "Bot ne '$cmd' le liya. Iska jawab user ke Telegram mein aayega." else "Bot ne '$cmd' mana kar diya: ${ack.optString("msg")}"
                }
            }
        }
        return "Command bheja par bot ka jawab nahi aaya. Laptop band ho sakta hai; Telegram mein dekh lo."
    }
}
