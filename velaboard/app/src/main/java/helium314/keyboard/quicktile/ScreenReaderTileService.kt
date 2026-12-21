// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.quicktile

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import helium314.keyboard.screenreader.ScreenReaderController

/**
 * Quick-settings tile for the screen reader. One tap starts reading the
 * current screen aloud, another tap stops it. When the accessibility service
 * is not enabled yet, the tile opens the accessibility settings instead.
 */
class ScreenReaderTileService : TileService() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        ScreenReaderController.stateListener = { handler.post { refresh() } }
        refresh()
    }

    override fun onStopListening() {
        ScreenReaderController.stateListener = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (!ScreenReaderController.isAttached()) {
            handler.post {
                Toast.makeText(
                    applicationContext,
                    "Enable Vela screen reading in accessibility settings",
                    Toast.LENGTH_LONG
                ).show()
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
            return
        }
        if (ScreenReaderController.isReading()) {
            ScreenReaderController.stop()
            refresh()
        } else {
            // The quick-settings shade is the active window while it is open.
            // Start after it collapses so the app behind it gets read.
            handler.postDelayed({
                ScreenReaderController.start()
                refresh()
                if (ScreenReaderController.isReading()) {
                    Toast.makeText(
                        applicationContext,
                        "Reading screen. Tap the tile again to stop.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }, SHADE_COLLAPSE_DELAY_MS)
        }
    }

    private companion object {
        const val SHADE_COLLAPSE_DELAY_MS = 600L
    }

    private fun refresh() {
        handler.post {
            qsTile?.apply {
                state = if (ScreenReaderController.isReading()) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                label = "Read screen"
                updateTile()
            }
        }
    }
}
