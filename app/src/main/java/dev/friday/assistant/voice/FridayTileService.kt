package dev.friday.assistant.voice

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * A switch for "Hey Friday" in the notification shade. Android only lets a microphone service start
 * from a user action, and a tap on a tile counts, so this is how to turn listening back on without
 * opening the app, for instance after the phone has restarted or the system has stopped the service.
 */
class FridayTileService : TileService() {

    override fun onStartListening() = refresh()

    override fun onClick() {
        if (!dev.friday.assistant.Settings(this).master) return // master switch is off: the tile does nothing
        if (FridayService.running) {
            // On means on: the tile only puts Friday to sleep or wakes her. A sleeping Friday still hears "Friday call ..." and
            // "Friday message ...", which a stopped one cannot. A full stop is the notification's "Band karo".
            FridayService.toggleSleep(this)
            qsTile?.apply {
                val asleepNext = !dev.friday.assistant.Settings(this@FridayTileService).asleep
                state = if (asleepNext) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
                label = "Friday"
                if (Build.VERSION.SDK_INT >= 29) subtitle = if (asleepNext) "So rahi (call chalega)" else "Jaagi"
                updateTile()
            }
            return
        } else {
            // Starting the microphone service needs a visible screen, so go through one.
            openScreen(QuickStartActivity::class.java)
        }
        // The service takes a moment to start or stop, so show the state it is heading for.
        qsTile?.apply {
            state = if (FridayService.running) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            updateTile()
        }
    }

    private fun refresh() {
        qsTile?.apply {
            label = "Friday"
            val asleep = FridayService.running && dev.friday.assistant.Settings(this@FridayTileService).asleep
            state = if (FridayService.running && !asleep) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= 29) subtitle = when {
                !FridayService.running -> "Band hai"
                asleep -> "So rahi (call chalega)"
                else -> "Jaagi"
            }
            updateTile()
        }
    }

    @Suppress("DEPRECATION")
    private fun openScreen(screen: Class<*>) {
        val intent = Intent(this, screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            startActivityAndCollapse(intent)
        }
    }
}
