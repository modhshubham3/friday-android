package dev.friday.assistant.assistant

import android.service.voice.VoiceInteractionService
import dev.friday.assistant.Settings
import dev.friday.assistant.voice.FridayService
import dev.friday.assistant.voice.VoiceLog

/**
 * What makes Friday the phone's own assistant (Settings > Apps > Default apps > Digital assistant app). Android then starts this by
 * itself at boot and keeps it, so when the listening service has been stopped or killed, this is the one thing that is still there
 * to bring it back.
 */
class FridayVoiceService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        VoiceLog.add(this, "Assistant service tayyar (phone ne Friday ko assistant maana)")
        bringBack()
    }

    /** Starts the listening service again if the user wanted it on. Android may still refuse a microphone service from here; the log says so. */
    private fun bringBack() {
        if (!Settings(this).master || !Settings(this).voiceWanted || FridayService.running) return
        try {
            FridayService.start(this)
            VoiceLog.add(this, "Assistant ne Friday ko wapas chalu karne ki koshish ki")
        } catch (e: Exception) {
            VoiceLog.add(this, "Assistant se service start nahi hui: ${e.message}")
        }
    }
}
