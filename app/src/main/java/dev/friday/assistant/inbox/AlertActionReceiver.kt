package dev.friday.assistant.inbox

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.friday.assistant.voice.FridayService

/** The buttons under a message alert: two ready answers sent at once, and one that has Friday ask what to write. */
class AlertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra("id", 0L)
        if (id == 0L) return
        val manager = context.getSystemService(NotificationManager::class.java)
        when (intent.action) {
            QUICK -> {
                val ok = ReplyHandles.send(context, id, intent.getStringExtra("text").orEmpty())
                if (ok) manager.cancel(1000 + (id % 5000).toInt())
                else android.widget.Toast.makeText(context, "Bhej nahi paya, chat ab notification me nahi hai", android.widget.Toast.LENGTH_LONG).show()
            }
            VOICE -> {
                manager.cancel(1000 + (id % 5000).toInt())
                if (FridayService.running) FridayService.replyByVoice(context, id)
                else android.widget.Toast.makeText(context, "Friday chalu nahi hai, pehle usse on karo", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        const val QUICK = "dev.friday.assistant.ALERT_QUICK"
        const val VOICE = "dev.friday.assistant.ALERT_VOICE"
    }
}
