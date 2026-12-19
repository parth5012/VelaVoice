// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.screenreader

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Accessibility service that lets VelaBoard read the active screen aloud and
 * scroll it while reading. It does no reading on its own: the user starts and
 * stops a session (quick-settings tile), and [ScreenReaderController] drives
 * speech through [helium314.keyboard.tts.VelaTtsManager].
 */
class ScreenReaderService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        ScreenReaderController.attach(this)
    }

    override fun onDestroy() {
        ScreenReaderController.detach(this)
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        ScreenReaderController.onEvent(this, event)
    }
}
