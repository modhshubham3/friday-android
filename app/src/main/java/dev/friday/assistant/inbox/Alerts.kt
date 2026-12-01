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
        val builder = Notification.Builder(context, if (critical) LOUD else QUIET)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(who)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText("${e.app}: $body"))
                .setContentIntent(open)
                .setAutoCancel(true)
        // One tap to answer, without opening anything: only for chat messages that can still be replied to.
        if (e.kind == Kind.MESSAGE && ReplyHandles.has(e.id)) {
            fun action(label: String, code: Int, intent: Intent): Notification.Action =
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(context, R.drawable.ic_mic), label,
                    PendingIntent.getBroadcast(context, (e.id % 100000).toInt() * 4 + code, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
                ).build()
            fun quick(text: String) = Intent(context, AlertActionReceiver::class.java)
                .setAction(AlertActionReceiver.QUICK).putExtra("id", e.id).putExtra("text", text)
            builder.addAction(action("Ok 👍", 1, quick("Ok 👍")))
            builder.addAction(action("Busy hu, baad me", 2, quick("Abhi busy hu, thodi der me baat karta hu")))
            builder.addAction(action("Reply bolo", 3, Intent(context, AlertActionReceiver::class.java).setAction(AlertActionReceiver.VOICE).putExtra("id", e.id)))
        }
        manager.notify(1000 + (e.id % 5000).toInt(), builder.build())
    }
}
