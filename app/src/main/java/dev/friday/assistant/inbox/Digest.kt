package dev.friday.assistant.inbox

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.Notification
import dev.friday.assistant.R
import dev.friday.assistant.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar

/** Arms the evening alarm that produces the day's summary. */
object DigestScheduler {
    fun schedule(context: Context) {
        val settings = Settings(context)
        val times = (settings.digestExtra.split(",").mapNotNull { parse(it) } + listOfNotNull(parse(settings.briefTime)) + (settings.digestHour to settings.digestMinute)).distinct()
        val now = System.currentTimeMillis()
        val candidates = times.map { (h, m) ->
            Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= now) add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        val at = candidates.minByOrNull { it.timeInMillis }!!
        // Not an "exact" alarm: those need a special permission, and a summary a few minutes late costs nothing.
        context.getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.timeInMillis, pending(context))
    }

    private fun parse(text: String): Pair<Int, Int>? {
        val p = text.trim().split(":")
        val h = p.getOrNull(0)?.toIntOrNull() ?: return null
        val m = p.getOrNull(1)?.toIntOrNull() ?: 0
        return if (h in 0..23 && m in 0..59) h to m else null
    }

    private fun pending(context: Context) = PendingIntent.getBroadcast(
        context, 77, Intent(context, DigestReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

/** Runs when the evening alarm fires (and re-arms it after the phone restarts). */
class DigestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        if (!Settings(app).master) { DigestScheduler.schedule(app); return }
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            DigestScheduler.schedule(app)
            return
        }
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // A receiver gets only a few seconds, so if the model is slow the plain summary is used.
                // The evening summary always comes; the others only when something new matters, so a quiet day stays quiet.
                val settings = Settings(app)
                val now = Calendar.getInstance()
                val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
                val brief = settings.briefTime.split(":").let { (it.getOrNull(0)?.toIntOrNull() ?: -1) * 60 + (it.getOrNull(1)?.toIntOrNull() ?: 0) }
                if (settings.briefTime.isNotBlank() && brief >= 0 && Math.abs(nowMin - brief) < 20) {
                    val text = Briefing.text(app)
                    post(app, text, title = "Good morning")
                    // With earphones in, it is read out as well.
                    if (!settings.asleep && Privacy.privateOutput(app)) dev.friday.assistant.voice.FridayService.speak(app, text)
                    return@launch
                }
                val evening = Math.abs((now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)) - (settings.digestHour * 60 + settings.digestMinute)) < 45
                if (evening || InboxDb.get(app).pending(Inbox.DIGEST, 1).isNotEmpty()) {
                    val text = withTimeoutOrNull(9_000) { Inbox.digest(app, english = true) } ?: Inbox.localDigest(app)
                    post(app, text)
                }
            } finally {
                DigestScheduler.schedule(app)
                pending.finish()
            }
        }
    }

    private fun post(context: Context, text: String, title: String = "Aaj ka summary") {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("friday_digest", "Din ka summary", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context, 78, Intent(context, InboxActivity::class.java).putExtra(InboxActivity.EXTRA_SPEAK, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            78,
            Notification.Builder(context, "friday_digest")
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(title)
                .setContentText(text.take(90))
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }
}
