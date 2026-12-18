package run.freefall.android

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: pause/resume voice wake or continuous conversation without opening the app. */
class FreehandTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val st = AgentBus.state
        val svc = FreefallService.instance
        if (svc == null || !st.running) {
            val i = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pi = PendingIntent.getActivity(
                this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            runCatching {
                if (Build.VERSION.SDK_INT >= 34) {
                    startActivityAndCollapse(pi)
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(i)
                }
            }
            return
        }
        when {
            st.paused -> svc.resumeAgent()
            st.wake || st.continuous -> svc.pauseAgent()
            else -> svc.startWakeWord()
        }
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val st = AgentBus.state
        val active = st.running && !st.paused && (st.wake || st.continuous)
        tile.label = "Freehand Voice"
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !st.running -> "Tap to open"
                st.paused -> "Paused · Tap to resume"
                st.wake -> "Listening for wake word"
                st.continuous -> "Continuous conversation"
                else -> "Tap to enable wake word"
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.icon = Icon.createWithResource(this, R.drawable.ic_stat)
        }
        tile.updateTile()
    }
}
