package dev.friday.assistant.inbox

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * The morning briefing: today's date, today's calendar, and what needs the user from the night. Built on the phone from local data,
 * with no model, so it comes on time even when every model is out of quota.
 */
object Briefing {
    fun text(context: Context): String {
        val now = Date()
        val out = StringBuilder()
        out.append("Good morning, boss. Aaj ").append(SimpleDateFormat("EEEE, d MMMM", Locale.ENGLISH).format(now)).append(" hai.\n")

        val events = todaysEvents(context)
        when {
            events == null -> out.append("Calendar dekhne ki permission nahi hai.\n")
            events.isEmpty() -> out.append("Aaj calendar mein kuch nahi hai.\n")
            else -> {
                out.append("Aaj ke kaam: ")
                out.append(events.joinToString("; ") { (time, title) -> if (time.isEmpty()) title else "$time $title" }).append(".\n")
            }
        }

        val db = InboxDb.get(context)
        People.attach(context)
        val waiting = db.pending(Inbox.DIGEST, 8)
        if (waiting.isEmpty()) {
            out.append("Raat se koi zaroori message ya mail nahi aaya.")
        } else {
            val people = waiting.filter { People.find(it.sender) != null }
            val rest = waiting - people.toSet()
            if (people.isNotEmpty()) {
                out.append("Khaas logon se: ")
                out.append(people.joinToString("; ") { e ->
                    val rel = People.find(e.sender)?.relation?.takeIf { it.isNotBlank() }
                    (if (rel != null) "${e.sender} ($rel)" else e.sender) + ": " + if (e.sensitive) "paise ki baat" else Inbox.clip(e.text, 90)
                }).append(".\n")
            }
            if (rest.isNotEmpty()) {
                out.append("Baaki zaroori: ")
                out.append(rest.take(4).joinToString("; ") { e -> e.sender + ": " + if (e.sensitive) "paise ki baat" else Inbox.clip(e.text, 70) }).append(".")
            }
        }
        return out.toString().trim()
    }

    /** (time, title) for today, soonest first. Null when the calendar may not be read. */
    private fun todaysEvents(context: Context): List<Pair<String, String>>? {
        if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return null
        val start = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }
        val end = (start.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, start.timeInMillis); ContentUris.appendId(it, end.timeInMillis)
        }.build()
        val fmt = SimpleDateFormat("h:mm a", Locale.ENGLISH)
        return runCatching {
            val rows = mutableListOf<Pair<String, String>>()
            context.contentResolver.query(
                uri, arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.ALL_DAY),
                null, null, "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { c ->
                while (c.moveToNext() && rows.size < 6) {
                    val title = c.getString(0)?.takeIf { it.isNotBlank() } ?: continue
                    rows += (if (c.getInt(2) == 1) "" else fmt.format(Date(c.getLong(1)))) to title
                }
            }
            rows
        }.getOrNull()
    }
}
