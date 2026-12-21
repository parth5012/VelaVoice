// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.screenreader

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.velavoice.sdk.PrivacyGuard
import com.velavoice.sdk.tts.SpeakerListener
import helium314.keyboard.tts.VelaTtsManager

/**
 * Drives one read-the-screen session: speaks the visible lines of the active
 * window, scrolls forward when the speech queue drains, and stops on a
 * sensitive field, when the screen cannot scroll anymore, or on user stop.
 *
 * Process-wide singleton shared by the accessibility service and the tile.
 */
object ScreenReaderController {

    private const val MAX_SCROLLS = 200
    private const val MAX_EMPTY_SCROLLS = 2
    private const val SETTLE_MS = 1200L
    private const val DEBOUNCE_MS = 250L
    private const val MAX_SPOKEN_MEMORY = 120
    private const val MAX_START_ATTEMPTS = 30
    private const val START_RETRY_MS = 300L

    private var service: ScreenReaderService? = null
    private val handler = Handler(Looper.getMainLooper())
    private val spoken = LinkedHashSet<String>()
    private var reading = false
    private var pending: Runnable? = null
    private var pendingStart: Runnable? = null
    private var emptyScrolls = 0
    private var scrolls = 0
    private var startAttempts = 0

    /** Notified on the main thread when a session starts or stops. */
    @Volatile
    var stateListener: ((Boolean) -> Unit)? = null

    fun isAttached(): Boolean = service != null

    fun isReading(): Boolean = reading

    fun attach(service: ScreenReaderService) {
        this.service = service
    }

    fun detach(service: ScreenReaderService) {
        if (this.service === service) {
            stop()
            this.service = null
        }
    }

    /** Starts or stops reading. Returns true while a session is active. */
    fun toggle(): Boolean {
        if (reading) stop() else start()
        return reading
    }

    fun start(): Boolean {
        val svc = service ?: return false
        if (reading) return true
        val focused = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && PrivacyGuard.isSensitiveAccessibilityNode(focused)) return false
        val root = svc.rootInActiveWindow ?: return false
        // The tile is tapped inside the quick-settings shade; that shade is the
        // active window for a moment after the tap. Wait until it collapses
        // instead of reading the shade itself.
        if (root.packageName == SYSTEM_UI_PACKAGE) {
            if (startAttempts >= MAX_START_ATTEMPTS) {
                startAttempts = 0
                return false
            }
            startAttempts++
            scheduleStartRetry()
            return true
        }
        startAttempts = 0

        reading = true
        spoken.clear()
        emptyScrolls = 0
        scrolls = 0
        VelaTtsManager.init(svc)
        VelaTtsManager.listener = object : SpeakerListener {
            override fun onSpeakingFinished() {
                handler.post { onQueueDrained() }
            }

            override fun onError(message: String) {
                handler.post { stop() }
            }
        }
        stateListener?.invoke(true)
        speakVisible(svc, root)
        return true
    }

    fun stop() {
        pendingStart?.let { handler.removeCallbacks(it) }
        pendingStart = null
        startAttempts = 0
        if (!reading) return
        reading = false
        pending?.let { handler.removeCallbacks(it) }
        pending = null
        VelaTtsManager.stop()
        VelaTtsManager.listener = null
        stateListener?.invoke(false)
    }

    fun onEvent(svc: ScreenReaderService, event: AccessibilityEvent) {
        if (!reading) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> pending?.let { runnable ->
                handler.removeCallbacks(runnable)
                handler.postDelayed(runnable, DEBOUNCE_MS)
            }

            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val focused = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && PrivacyGuard.isSensitiveAccessibilityNode(focused)) stop()
            }
        }
    }

    private fun speakVisible(svc: AccessibilityService, root: AccessibilityNodeInfo) {
        if (!reading) return
        val focused = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && PrivacyGuard.isSensitiveAccessibilityNode(focused)) {
            stop()
            return
        }
        val lines = mutableListOf<String>()
        collectReadableLines(root, lines)

        val fresh = mutableListOf<String>()
        for (line in lines) {
            if (spoken.add(line)) {
                fresh.add(line)
                while (spoken.size > MAX_SPOKEN_MEMORY) {
                    val oldest = spoken.iterator()
                    if (oldest.hasNext()) {
                        oldest.next()
                        oldest.remove()
                    } else {
                        break
                    }
                }
            }
        }

        if (fresh.isEmpty()) {
            scrollAndContinue(svc, root)
            return
        }
        emptyScrolls = 0
        if (!VelaTtsManager.speak(svc, fresh.joinToString("\n"))) stop()
    }

    private fun scrollAndContinue(svc: AccessibilityService, root: AccessibilityNodeInfo) {
        if (!reading) return
        if (scrolls >= MAX_SCROLLS || emptyScrolls > MAX_EMPTY_SCROLLS) {
            stop()
            return
        }
        val scrollable = findScrollableNode(root)
        if (scrollable == null) {
            stop()
            return
        }
        val scrolled = try {
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        } catch (e: Exception) {
            false
        }
        if (!scrolled) {
            stop()
            return
        }
        scrolls++
        emptyScrolls++
        scheduleRead(svc)
    }

    private fun scheduleRead(svc: AccessibilityService) {
        pending?.let { handler.removeCallbacks(it) }
        val runnable = Runnable {
            pending = null
            if (!reading) return@Runnable
            val root = svc.rootInActiveWindow
            if (root == null) stop() else speakVisible(svc, root)
        }
        pending = runnable
        handler.postDelayed(runnable, SETTLE_MS)
    }

    private fun onQueueDrained() {
        if (!reading) return
        val svc = service ?: return
        val root = svc.rootInActiveWindow
        if (root == null) stop() else scrollAndContinue(svc, root)
    }

    private fun scheduleStartRetry() {
        pendingStart?.let { handler.removeCallbacks(it) }
        val runnable = Runnable {
            pendingStart = null
            start()
        }
        pendingStart = runnable
        handler.postDelayed(runnable, START_RETRY_MS)
    }

    private fun collectReadableLines(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null || !node.isVisibleToUser) return
        if (node.isPassword) return
        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() && out.lastOrNull() != text) out.add(text)
        val description = node.contentDescription?.toString()?.trim().orEmpty()
        if (description.isNotEmpty() && out.lastOrNull() != description) out.add(description)
        for (i in 0 until node.childCount) {
            collectReadableLines(node.getChild(i), out)
        }
    }

    private fun findScrollableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || !node.isVisibleToUser) return null
        if (node.isScrollable &&
            node.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD } == true
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            findScrollableNode(node.getChild(i))?.let { return it }
        }
        return null
    }

    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
}
