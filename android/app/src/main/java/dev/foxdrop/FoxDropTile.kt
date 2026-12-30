package dev.foxdrop

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile "FoxDrop": the master switch. On = receiver running plus 10 minutes visible over Wi-Fi Direct
 * to paired computers. Off = everything FoxDrop stopped (receiver, discovery, Wi-Fi Direct, doorbell, locks), and
 * FoxDrop isn't offered in the share sheet.
 */
class FoxDropTile : TileService() {
    companion object {
        private const val SWITCH_MS = 2000L
        /** While switching: the state the user asked for (the service needs a moment to start or stop). */
        @Volatile private var wanted: Boolean? = null
        @Volatile private var switchingUntil = 0L

        fun refresh(c: Context) {
            try { requestListeningState(c, ComponentName(c, FoxDropTile::class.java)) } catch (_: Exception) {}
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        update()
    }

    override fun onClick() {
        super.onClick()
        if (SystemClock.elapsedRealtime() < switchingUntil) return    // still switching: a double tap must not undo it
        val on = !ReceiverService.running
        when {
            !on -> ReceiverService.stop(this)
            !Direct.allowed(this) -> return openApp()                // asks for the Wi-Fi Direct permission
            else -> try { ReceiverService.startWindow(this) } catch (_: Exception) { return openApp() }
        }
        wanted = on
        switchingUntil = SystemClock.elapsedRealtime() + SWITCH_MS
        update()
        Handler(Looper.getMainLooper()).postDelayed({ wanted = null; update() }, SWITCH_MS)
    }

    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }

    private fun update() {
        val t = qsTile ?: return
        val on = wanted ?: ReceiverService.running
        t.icon = Icon.createWithResource(this, R.drawable.ic_paw)
        t.label = "FoxDrop"
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.subtitle = when {
            wanted == true -> "Starting…"
            wanted == false -> "Off"
            ReceiverService.windowActive() -> "On · visible nearby"
            on -> "On"
            else -> "Off"
        }
        t.updateTile()
    }
}
