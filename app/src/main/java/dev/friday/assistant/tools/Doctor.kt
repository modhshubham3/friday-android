package dev.friday.assistant.tools

import android.Manifest
import android.content.Context
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.UserManager
import android.provider.Settings as AndroidSettings
import dev.friday.assistant.Settings
import dev.friday.assistant.agent.FridayAccessibility
import dev.friday.assistant.voice.FridayService

/** One honest list of what is on and what is not, so a call or message that fails can be traced without guessing. */
object Doctor {
    fun report(context: Context): String {
        val settings = Settings(context)
        val rows = mutableListOf<Pair<Boolean, String>>()
        fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        rows += granted(Manifest.permission.RECORD_AUDIO) to "Mic permission"
        rows += FridayService.running to "Friday chalu hai (sunne wali service)" + if (FridayService.running && settings.asleep) " (par abhi SO rahi hai: 'Friday wake up' bolo ya notification me Jaago dabao)" else ""
        val assistant = AndroidSettings.Secure.getString(context.contentResolver, "assistant").orEmpty()
        rows += assistant.contains(context.packageName) to "Friday phone ki Digital Assistant hai (boot par khud chalu hone aur power button ke liye): Settings > Apps > Default apps > Digital assistant app"
        rows += granted(Manifest.permission.CALL_PHONE) to "Call permission (Phone)"
        rows += granted(Manifest.permission.READ_CONTACTS) to "Contacts permission"
        rows += FridayAccessibility.isEnabled(context) to "Accessibility chalu (WhatsApp Send dabane ke liye)"
        val listeners = AndroidSettings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        rows += listeners.contains(context.packageName) to "Notification access (messages padhne ke liye)"
        rows += context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) to "Battery: Unrestricted (warna phone Friday ko maar deta hai)"
        val whatsapps = runCatching {
            val apps = context.getSystemService(LauncherApps::class.java)
            context.getSystemService(UserManager::class.java).userProfiles.sumOf { apps.getActivityList("com.whatsapp", it).size }
        }.getOrDefault(1)
        rows += (whatsapps <= 1 || FridayAccessibility.isEnabled(context)) to
            if (whatsapps > 1) "$whatsapps WhatsApp mile (clone): Friday '${if (settings.whatsappClone) "WhatsApp 1" else "WhatsApp"}' chunegi" else "WhatsApp: ek hi hai"
        return "Friday ki jaanch:\n" + rows.joinToString("\n") { (ok, text) -> (if (ok) "OK  " else "NAHI ") + text }
    }
}
