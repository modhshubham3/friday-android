package dev.friday.assistant.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import dev.friday.assistant.voice.FridayService
import dev.friday.assistant.voice.QuickStartActivity
import dev.friday.assistant.voice.VoiceLog

class FridaySessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = FridaySession(this)
}

/**
 * Shown when the user holds the power button (or the assistant gesture). Friday has no screen of its own here: it makes sure the listening
 * service is on, and closes. A screen the user can see is what lets Android start the microphone service.
 */
class FridaySession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        VoiceLog.add(context, "Power button se Friday bulayi gayi")
        if (!FridayService.running) {
            runCatching { startAssistantActivity(Intent(context, QuickStartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { VoiceLog.add(context, "Assistant se QuickStart nahi khuli: ${it.message}") }
        }
        hide()
    }
}
