package dev.friday.assistant.inbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.friday.assistant.R

/**
 * A notification of Friday's own for a message that matters, sent at once and not only in the evening summary.
 * People who matter and urgent words come with sound and a banner; other important things arrive quietly.
 */
object Alerts {
    private const val LOUD = "friday_vip"
    private const val QUIET = "friday_important"

    fun notify(context: Context, e: Event, critical: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(LOUD, "Zaroori (aawaaz ke saath)", NotificationManager.IMPORTANCE_HIGH))
        manager.createNotificationChannel(NotificationChannel(QUIET, "Important (shaant)", NotificationManager.IMPORTANCE_LOW))
        val person = People.find(e.sender)
        val who = if (person != null && person.relation.isNotBlank()) "${e.sender} (${person.relation})" else e.sender
        val body = if (e.sensitive) "Paise se judi ${e.app} ki baat aayi" else Inbox.clip(e.text, 180)
        val open = PendingIntent.getActivity(
            context, 90, Intent(context, InboxActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            1000 + (e.id % 5000).toInt(),
            Notification.Builder(context, if (critical) LOUD else QUIET)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(who)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText("${e.app}: $body"))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }
}
