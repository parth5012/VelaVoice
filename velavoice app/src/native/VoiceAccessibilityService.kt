package com.velavoice.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.database.sqlite.SQLiteDatabase
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.sqrt
import com.velavoice.sdk.whisper.WhisperEngine
import com.velavoice.sdk.whisper.WhisperConfig
import com.velavoice.sdk.cleaner.TextCleaner
import com.velavoice.sdk.cleaner.CleanerConfig
import com.velavoice.sdk.cleaner.DictionaryKeywords
import com.velavoice.sdk.cleaner.PersonalDictionary
import com.velavoice.sdk.ui.WaveformView
import com.velavoice.sdk.StreamingTranscriptionCallback
import com.velavoice.sdk.RevisionMarker
import com.velavoice.sdk.StreamConfig
import com.velavoice.sdk.VelaException
import com.velavoice.sdk.StreamingPipeline
import com.velavoice.sdk.PrivacyGuard
import com.velavoice.sdk.TextCommitter
import com.velavoice.sdk.InsertionTarget
import com.velavoice.sdk.sanitizeForInsertion
import com.velavoice.sdk.shouldCommitTranscript
import com.velavoice.sdk.shouldInsertIntoTarget
import com.velavoice.sdk.performWithClipboardRestore
import com.velavoice.sdk.sanitizeApiErrorBody
import com.velavoice.sdk.AudioRecorder
import com.velavoice.sdk.AmplitudeCoalescer
import com.velavoice.sdk.ModelRegistry
import com.velavoice.sdk.tts.SpeakerListener
import com.velavoice.sdk.tts.VelaSpeaker

class VoiceAccessibilityService : AccessibilityService() {
    private var windowManager: WindowManager? = null
    private var floatingLayout: FrameLayout? = null

    /**
     * Capture-loop guard (`while (isRecording)`, written from main thread,
     * read by the capture thread). Volatile so the stop is always observed
     * promptly (F14, ticket #229). Plain guard could never observe stop →
     * mic leak + full join timeouts.
     */
    @Volatile
    private var isRecording = false
    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    private val recordedAudioData = ByteArrayOutputStream()

    /**
     * Single user-facing message shown whenever no local model is available,
     * on every surface (batch + streaming). Aligned per F13 follow-up on map
     * #212 ticket #244: both paths must report the identical missing-model
     * error state — the old streaming wording (bare model-not-found string)
     * and the batch wording differed before this alignment.
     */
    private val missingModelMessage = "Model missing — open Vela settings"

    /**
     * Amplitude meter throttle (map #105 ticket #113): the batch capture loop
     * and the streaming callback fire per read buffer (~50/s); each used to
     * allocate a `post {}` runnable on the main thread. The coalescer keeps
     * the latest sample and grants at most one post per 66 ms (~15 Hz);
     * offers while the pane is hidden grant nothing.
     */
    private val amplitudeCoalescer = AmplitudeCoalescer()
    /**
     * Pane visibility mirror for the capture thread (main-thread writes,
     * volatile read). Set alongside every `controlPane.visibility` change.
     */
    @Volatile
    private var controlPaneVisible = false
    /**
     * The SINGLE amplitude runnable (ticket #113): drains the latest
     * coalesced sample; at most one instance is ever queued ([pending] guard).
     */
    private val amplitudeRunnable = Runnable {
        amplitudeCoalescer.poll(SystemClock.uptimeMillis())?.let { waveformView.addAmplitude(it) }
    }

    private lateinit var statusText: TextView
    private lateinit var waveformView: WaveformView
    private lateinit var micButton: Button
    private lateinit var readButton: Button
    private lateinit var controlPane: LinearLayout
    private lateinit var dragHandle: View

    // Screen reading (on-device TTS): reads the active window aloud and
    // scrolls it forward when the spoken queue drains.
    private var speaker: VelaSpeaker? = null
    private var isReadingScreen = false
    private val readHandler = Handler(Looper.getMainLooper())
    private val spokenLines = LinkedHashSet<String>()
    private var pendingScroll: Runnable? = null
    private var emptyScrolls = 0
    private var scrollCount = 0

    private val SAMPLE_RATE = 16000
    private val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    private val BUFFER_SIZE = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)

    // ── Model-path + engine cache (map #97, ticket #101) ────────────────────
    // The batch path used to open the companion app's models.db cross-app AND
    // construct a WhisperEngine (tens-of-MB mmap) once per capture. Both are
    // owned by the service for its lifetime: a NON-null path is cached until
    // the cached file vanishes, while a null resolution is re-queried next
    // call (a model may download later — review blocker 1). The engine is
    // built lazily under the service monitor and freed exactly once via
    // freeWhisperEngine() in onDestroy (review blocker 3). onDestroy is the
    // single invalidation point (next to TextCleaner.clearCache, the #96 cache).
    @Volatile
    private var cachedWhisperModelPath: String? = null
    @Volatile
    private var whisperModelPathResolved = false
    @Volatile
    private var cachedLlmModelPath: String? = null
    @Volatile
    private var llmModelPathResolved = false
    @Volatile
    private var cachedWhisperEngine: WhisperEngine? = null
    private var cachedWhisperEnginePath: String? = null

    // Streaming state
    private var isStreaming = false
    private var streamingMode = "instant"
    private var transcriptionMode = "local"
    private var streamingPipeline: StreamingPipeline? = null
    /**
     * Single commit-text owner (map #105 ticket #107): the SAME [TextCommitter]
     * type the IME path holds. Streaming partials replace their owned span
     * and finals replace the trailing partial (#108 revision ranges), so text
     * inserted while a field is focused can never double-insert.
     */
    private val textCommitter = TextCommitter()
    // Single-thread executor for the streaming final TextCleaner pass (no
    // thread churn: one background thread, no new deps beyond java.util.concurrent).
    private val streamingCleanupExecutor = Executors.newSingleThreadExecutor()
    /**
     * Set when a privacy recheck aborts streaming: suppresses the trailing
     * onFinal save/insert so the aborted tail is discarded (map #130 #133).
     */
    @Volatile
    private var streamingCancelled = false
    /**
     * Monotonic streaming-session id, bumped on every start and every abort
     * (map #130 PR #137 fix, extended to the batch recording path in PR
     * #138). A queued onFinal cleanup captures it and rejects itself when the
     * id has moved on, so a slow final can never insert or save its text
     * under a newer session. Batch startRecording() also bumps it and the
     * async batch transcription in stopRecording() captures + checks it, so a
     * stale batch result can never save under a newer session either.
     */
    @Volatile
    private var streamingSessionId = 0

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val eventType = event.eventType
        if (eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // Focus moved: abort a running voice session if the new field is
            // sensitive (map #130 ticket #133, mirrors keyboard #78).
            // Accessibility events are high-volume — guard with
            // is-session-active FIRST so the hot path stays a no-op.
            if (isSessionActive()) {
                recheckSessionPrivacy()
            }
            // Screen reading must also stop when focus lands on a sensitive
            // field (password / PII): never read those aloud. A null focus is
            // fine for reading arbitrary screens, so only a real node blocks.
            val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (isReadingScreen && focused != null &&
                PrivacyGuard.isSensitiveAccessibilityNode(focused)
            ) {
                stopScreenReading()
            }
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && isReadingScreen) {
            // Content changed after a scroll: continue sooner than the settle
            // timeout, but debounce so mid-render snapshots are not spoken.
            pendingScroll?.let { pending ->
                readHandler.removeCallbacks(pending)
                readHandler.postDelayed(pending, CONTENT_CHANGE_DEBOUNCE_MS)
            }
        }
    }

    override fun onInterrupt() {
        // Not needed
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d("VoiceAccessibility", "Service Connected")
        setupFloatingButton()
        setupSpeaker()
    }

    private fun setupFloatingButton() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.density

        floatingLayout = FrameLayout(this)

        val floatingLayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (20 * density).toInt()
            y = (20 * density).toInt()
        }

        val isDark = true
        val baseBgColor = Color.parseColor(if (isDark) "#1e1e2e" else "#eff1f5")
        val crustColor = Color.parseColor(if (isDark) "#11111b" else "#dce0e8")
        val mainTextColor = Color.parseColor(if (isDark) "#cdd6f4" else "#4c4f69")
        val micColor = Color.parseColor(if (isDark) "#a6e3a1" else "#40a02b")
        val micTextColor = Color.parseColor("#11111b")

        val sansSerifMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val sansSerifLight = Typeface.create("sans-serif-light", Typeface.NORMAL)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(baseBgColor)
            setPadding((8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt())
            background = createCapsuleDrawable(baseBgColor, 16 * density)
        }


        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (4 * density).toInt()
            }
        }


        dragHandle = View(this).apply {
            layoutParams = LinearLayout.LayoutParams((32 * density).toInt(), (8 * density).toInt()).apply {
                weight = 1f
            }
            background = createCapsuleDrawable(crustColor, 4 * density)
        }

        headerRow.addView(dragHandle)
        container.addView(headerRow)

        controlPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                (200 * density).toInt(),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }


        statusText = TextView(this).apply {
            text = "Ready"
            textSize = 12f
            typeface = sansSerifLight
            setTextColor(mainTextColor)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, (4 * density).toInt())
        }


        waveformView = WaveformView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (56 * density).toInt()
            ).apply {
                bottomMargin = (8 * density).toInt()
            }
        }

        controlPane.addView(statusText)
        controlPane.addView(waveformView)
        container.addView(controlPane)

        micButton = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                (56 * density).toInt(),
                (56 * density).toInt()
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            styleButton(this, "🎤", micColor, micTextColor, density, sansSerifMedium)
            setOnClickListener {
                toggleRecording()
            }
        }

        container.addView(micButton)

        val readColor = Color.parseColor(if (isDark) "#89b4fa" else "#1e66f5")
        readButton = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                (56 * density).toInt(),
                (56 * density).toInt()
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (8 * density).toInt()
            }
            styleButton(this, "🔊", readColor, micTextColor, density, sansSerifMedium)
            contentDescription = "Read the screen aloud"
            setOnClickListener { toggleScreenReading() }
        }
        container.addView(readButton)

        floatingLayout?.addView(container)

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        dragHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = floatingLayoutParams.x
                    initialY = floatingLayoutParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    floatingLayoutParams.x = initialX + (event.rawX - initialTouchX).toInt()
                    floatingLayoutParams.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager?.updateViewLayout(floatingLayout, floatingLayoutParams)
                    true
                }
                else -> false
            }
        }

        // Always visible while the accessibility service is enabled: screen
        // reading must be reachable in apps where no keyboard is open.
        floatingLayout?.visibility = View.VISIBLE
        windowManager?.addView(floatingLayout, floatingLayoutParams)
    }

    private fun styleButton(button: Button, text: String, bgColor: Int, textColor: Int, density: Float, typeface: Typeface) {
        button.apply {
            this.text = text
            this.typeface = typeface
            this.setTextColor(textColor)
            this.isAllCaps = false
            this.background = createCapsuleDrawable(bgColor, 100f * density)
            this.gravity = Gravity.CENTER
        }
    }


    /**
     * Privacy classification captured when a session starts (map #72 ticket #76).
     * Fail-closed: no focused node or unknown focus => treated as sensitive.
     */
    @Volatile
    private var sessionPrivacySensitive = false

    /**
     * Node identity captured when a session starts (map #105 ticket #109).
     * [AccessibilityNodeInfo] handles go stale when focus moves, so every
     * insert re-resolves the target and compares it against this snapshot —
     * a known start that no longer matches is a clean no-op, never text
     * sprayed into a different app's field.
     */
    @Volatile
    private var sessionTarget: InsertionTarget? = null

    private fun refreshSessionPrivacySensitive() {
        sessionPrivacySensitive = PrivacyGuard.isSensitiveAccessibilityNode(
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        )
    }

    /** True while a voice session may still be recording or streaming (map #130 ticket #133). */
    private fun isSessionActive(): Boolean {
        return isRecording || isStreaming
    }

    /**
     * Re-evaluate the privacy verdict while a session runs (map #130 ticket #133,
     * mirrors keyboard #78 recheckSessionPrivacy).
     * Focus can change without the session stopping; if the verdict flips to
     * sensitive after a non-sensitive start, abort (fail closed) and discard
     * audio — never transcribe/save/insert the tail.
     * A session already started sensitive is never touched, and outside an
     * active session this is a no-op so the high-volume accessibility hot path
     * stays cheap. Never widens: only false→true, never true→false.
     */
    private fun recheckSessionPrivacy() {
        if (!isSessionActive()) return
        if (sessionPrivacySensitive) return
        if (!PrivacyGuard.isSensitiveAccessibilityNode(findFocus(AccessibilityNodeInfo.FOCUS_INPUT))) return
        // Tighten-only: record the flip so any trailing onFinal stays gated.
        sessionPrivacySensitive = true
        cancelRecording()
        cancelStreamingTranscription()
    }

    /**
     * Abort batch capture and discard audio without transcription, save or
     * insert (map #130 ticket #133, #74 cancel semantics for VAS: no flush,
     * no save, no UI tail — never plain stopRecording which would transcribe).
     */
    private fun cancelRecording() {
        if (!isRecording) return
        isRecording = false
        try {
            audioRecord?.stop()
            audioRecord?.release()
            audioRecord = null
            // Bound join (map #130 ticket #133 fix): never block the caller
            // (often main) unbounded — ANR budget shared with AudioRecorder.cancel().
            recordingThread?.join(AudioRecorder.CANCEL_JOIN_TIMEOUT_MS)
            recordingThread = null
        } catch (e: Exception) {
            e.printStackTrace()
        }
        recordedAudioData.reset()
        Handler(Looper.getMainLooper()).post {
            statusText.text = "Ready"
            controlPane.visibility = View.GONE
            controlPaneVisible = false
            val density = resources.displayMetrics.density
            val micColor = Color.parseColor("#a6e3a1")
            micButton.background = createCapsuleDrawable(micColor, 100f * density)
        }
    }

    /**
     * Abort streaming and discard buffered audio without commit, save or
     * insert (map #130 ticket #133). Distinct from stopStreamingTranscription
     * which drives the single canonical onFinal clean+write; cancel suppresses
     * that trailing onFinal via streamingCancelled.
     */
    private fun cancelStreamingTranscription() {
        if (!isStreaming) return
        isStreaming = false
        streamingCancelled = true
        streamingSessionId++
        // Forget the owned span without touching the field (map #105 ticket
        // #107 cancel path): late markers from the dead session stay stale.
        textCommitter.discardOwnedRange()
        streamingPipeline?.stop()
        streamingPipeline?.release()
        streamingPipeline = null
        Handler(Looper.getMainLooper()).post {
            statusText.text = "Ready"
            controlPane.visibility = View.GONE
            controlPaneVisible = false
            val density = resources.displayMetrics.density
            val micColor = Color.parseColor("#a6e3a1")
            micButton.background = createCapsuleDrawable(micColor, 100f * density)
        }
    }

    private fun createCapsuleDrawable(backgroundColor: Int, cornerRadius: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(backgroundColor)
            setCornerRadius(cornerRadius)
        }
    }

    // ──────────────────────────────────────────────
    // Screen reading (on-device TTS)
    // ──────────────────────────────────────────────

    private fun setupSpeaker() {
        speaker = VelaSpeaker(this).also { tts ->
            tts.listener = object : SpeakerListener {
                override fun onSpeakingFinished() {
                    readHandler.post {
                        if (!isReadingScreen) return@post
                        val root = rootInActiveWindow
                        if (root == null) {
                            stopScreenReading()
                        } else {
                            scrollAndContinue(root)
                        }
                    }
                }

                override fun onError(message: String) {
                    Log.w("VoiceAccessibility", "TTS error: $message")
                    readHandler.post { if (isReadingScreen) stopScreenReading() }
                }
            }
        }
    }

    private fun toggleScreenReading() {
        if (isReadingScreen) stopScreenReading() else startScreenReading()
    }

    private fun startScreenReading() {
        if (isReadingScreen) return
        val tts = speaker ?: return
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && PrivacyGuard.isSensitiveAccessibilityNode(focused)) {
            Toast.makeText(this, "Sensitive screen: reading blocked", Toast.LENGTH_SHORT).show()
            return
        }
        tts.withReady { ready ->
            if (!ready) {
                Toast.makeText(this, "No offline text-to-speech voice available", Toast.LENGTH_SHORT).show()
                return@withReady
            }
            if (isReadingScreen) return@withReady
            val root = rootInActiveWindow
            if (root == null) {
                Toast.makeText(this, "No screen content to read", Toast.LENGTH_SHORT).show()
                return@withReady
            }
            isReadingScreen = true
            spokenLines.clear()
            emptyScrolls = 0
            scrollCount = 0
            updateReadButton()
            Toast.makeText(this, "Reading screen", Toast.LENGTH_SHORT).show()
            speakVisibleContent(root)
        }
    }

    private fun stopScreenReading() {
        if (!isReadingScreen) return
        isReadingScreen = false
        pendingScroll?.let { readHandler.removeCallbacks(it) }
        pendingScroll = null
        speaker?.stop()
        updateReadButton()
    }

    /**
     * Speaks every not-yet-spoken line of the active window, then scrolls.
     * Lines are remembered across scrolls so the same sentence is not read
     * twice; the memory is bounded so a long document cannot grow it forever.
     */
    private fun speakVisibleContent(root: AccessibilityNodeInfo) {
        if (!isReadingScreen) return
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && PrivacyGuard.isSensitiveAccessibilityNode(focused)) {
            stopScreenReading()
            return
        }
        val lines = mutableListOf<String>()
        collectReadableLines(root, lines)

        val fresh = mutableListOf<String>()
        for (line in lines) {
            if (spokenLines.add(line)) {
                fresh.add(line)
                while (spokenLines.size > MAX_SPOKEN_MEMORY) {
                    val oldest = spokenLines.iterator()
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
            scrollAndContinue(root)
            return
        }
        emptyScrolls = 0
        if (speaker?.speak(fresh.joinToString("\n")) != true) {
            stopScreenReading()
        }
    }

    /** Depth-first walk in reading order; password nodes are never spoken. */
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

    private fun scrollAndContinue(root: AccessibilityNodeInfo) {
        if (!isReadingScreen) return
        if (scrollCount >= MAX_SCROLLS || emptyScrolls > MAX_EMPTY_SCROLLS) {
            stopScreenReading()
            return
        }
        val scrollable = findScrollableNode(root)
        if (scrollable == null) {
            stopScreenReading()
            return
        }
        val scrolled = try {
            scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        } catch (e: Exception) {
            false
        }
        if (!scrolled) {
            stopScreenReading()
            return
        }
        scrollCount++
        emptyScrolls++
        scheduleReadAfterScroll()
    }

    private fun scheduleReadAfterScroll() {
        pendingScroll?.let { readHandler.removeCallbacks(it) }
        val runnable = Runnable {
            pendingScroll = null
            if (!isReadingScreen) return@Runnable
            val root = rootInActiveWindow
            if (root == null) {
                stopScreenReading()
                return@Runnable
            }
            speakVisibleContent(root)
        }
        pendingScroll = runnable
        // Fallback when the app does not emit TYPE_WINDOW_CONTENT_CHANGED.
        readHandler.postDelayed(runnable, SCROLL_SETTLE_MS)
    }

    private fun updateReadButton() {
        if (!::readButton.isInitialized) return
        val density = resources.displayMetrics.density
        val color = if (isReadingScreen) {
            Color.parseColor("#f38ba8")
        } else {
            Color.parseColor("#89b4fa")
        }
        readButton.text = if (isReadingScreen) "⏹" else "🔊"
        readButton.background = createCapsuleDrawable(color, 100f * density)
        readButton.contentDescription =
            if (isReadingScreen) "Stop reading the screen" else "Read the screen aloud"
    }

    private fun toggleRecording() {
        loadStreamingPreferences()
        if (streamingMode == "streamed") {
            if (isStreaming) {
                stopStreamingTranscription()
            } else {
                startStreamingTranscription()
            }
        } else {
            if (!isRecording) {
                startRecording()
            } else {
                stopRecording(runCleaner = true)
            }
        }
    }

    private fun startRecording() {
        if (isRecording) return
        refreshSessionPrivacySensitive()
        captureSessionTarget()
        isRecording = true
        // Generation-bound batch (map #130 PR #138 fix): the async batch
        // transcription in stopRecording() outlives the stop call, and a later
        // session resets sessionPrivacySensitive meanwhile. Bump the session
        // id at start so a stale batch completion can tell it is stale.
        streamingSessionId++
        recordedAudioData.reset()
        waveformView.clear()

        controlPane.visibility = View.VISIBLE
        // New meter session (ticket #113): first bar posts immediately and
        // hidden-drop lifts.
        amplitudeCoalescer.reset()
        controlPaneVisible = true
        statusText.text = "Recording..."

        val density = resources.displayMetrics.density
        val micRecordingColor = Color.parseColor("#f38ba8")
        micButton.background = createCapsuleDrawable(micRecordingColor, 100f * density)

        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                BUFFER_SIZE
            )

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                statusText.text = "Mic initialization failed"
                isRecording = false
                return
            }

            audioRecord?.startRecording()

            recordingThread = Thread({
                val buffer = ShortArray(BUFFER_SIZE / 2)
                val byteBuffer = ByteArray(BUFFER_SIZE)
                while (isRecording) {
                    val readResult = audioRecord?.read(buffer, 0, buffer.size) ?: 0
                    if (readResult > 0) {
                        var sum = 0.0
                        for (i in 0 until readResult) {
                            sum += buffer[i] * buffer[i]
                            val shortVal = buffer[i]
                            byteBuffer[i * 2] = (shortVal.toInt() and 0xff).toByte()
                            byteBuffer[i * 2 + 1] = ((shortVal.toInt() shr 8) and 0xff).toByte()
                        }
                        recordedAudioData.write(byteBuffer, 0, readResult * 2)

                        val rmss = sqrt(sum / readResult)
                        val normalized = (rmss / 32768.0f).toFloat()
                        // Coalesced meter (ticket #113): single shared runnable
                        // at ~15 Hz, dropped while hidden.
                        if (amplitudeCoalescer.offer(normalized, SystemClock.uptimeMillis(), controlPaneVisible)) {
                            waveformView.post(amplitudeRunnable)
                        }
                    }
                }
                Log.d("VoiceAccessibilityRecordThread", "Recording thread stopped")
            })

            recordingThread?.start()
        } catch (e: SecurityException) {
            statusText.text = "Mic permission denied"
            isRecording = false
        } catch (e: Exception) {
            statusText.text = "Error: ${e.message}"
            isRecording = false
        }
    }

    private fun stopRecording(runCleaner: Boolean) {
        if (!isRecording) return
        isRecording = false

        try {
            audioRecord?.stop()
            audioRecord?.release()
            audioRecord = null
            // F11 (ticket #230): the normal stop path must be bounded like
            // cancelRecording — an unbounded main-thread join wedges the
            // service whenever the capture thread stalls in native read().
            recordingThread?.join(AudioRecorder.CANCEL_JOIN_TIMEOUT_MS)
            recordingThread = null
        } catch (e: Exception) {
            e.printStackTrace()
        }

    statusText.text = "Processing..."
    val audioBytes = recordedAudioData.toByteArray()
    // Bind the async batch transcription to THIS session (map #130 PR #138
    // fix): capture id + verdict before spawning — a newer non-sensitive
    // session resets the live flag while transcription is still running.
    val sessionIdAtStop = streamingSessionId
    val sensitiveAtStop = sessionPrivacySensitive

    Thread({
        // Fail-fast stale batch (map #130 PR #138 fix): a newer session
        // already owns the service — never transcribe-then-save under it.
        // A second check before the save below covers a start that lands
        // DURING this transcription.
        if (sessionIdAtStop != streamingSessionId) return@Thread
        val prefs = this@VoiceAccessibilityService.getSharedPreferences("com.velavoice.app_preferences", Context.MODE_PRIVATE)
        val configuredMode = prefs.getString("transcriptionMode", null)
            ?: prefs.getString("vela_transcription_mode", "local") ?: "local"
        var rawTranscript = ""
        var errorMessage: String? = null

        // Resolve Gemini API key across app preferences and keyboard preferences
        var geminiKey = prefs.getString("geminiApiKey", "") ?: ""
        if (geminiKey.isBlank()) {
            geminiKey = prefs.getString("vela_gemini_api_key", "") ?: ""
        }
        if (geminiKey.isBlank()) {
            try {
                val keyboardContext = this@VoiceAccessibilityService.createPackageContext(
                    "helium314.keyboard",
                    Context.CONTEXT_IGNORE_SECURITY
                )
                val keyboardPrefs = keyboardContext.getSharedPreferences(
                    "helium314.keyboard_preferences",
                    Context.MODE_PRIVATE
                )
                geminiKey = keyboardPrefs.getString("vela_gemini_api_key", "") ?: ""
            } catch (ignored: Exception) {
            }
        }

        // Auto-switch to Gemini if user provided a Gemini key and hasn't explicitly downloaded a local model
        val mode = if (configuredMode == "local" && geminiKey.isNotBlank() && getWhisperModelPath(this@VoiceAccessibilityService) == null) {
            "gemini"
        } else {
            configuredMode
        }
        // Privacy gate (map #72 ticket #76): audio recorded while a sensitive field is
        // focused must never reach a cloud API. Falls back to local, or aborts.
        // Uses the verdict captured at stop (map #130 PR #138 fix), not the
        // live flag a newer session may have reset.
        val resolvedMode = PrivacyGuard.resolveTranscriptionMode(
            mode,
            sensitiveAtStop,
            getWhisperModelPath(this@VoiceAccessibilityService) != null
        )

        if (resolvedMode == null) {
            errorMessage = "Sensitive input: cloud transcription blocked and no local model available"
        } else if (resolvedMode == "gemini") {
            val apiKey = geminiKey
            val rawModel = prefs.getString("geminiModel", "")?.takeIf { it.isNotBlank() }
                ?: prefs.getString("vela_gemini_model", "gemini-3.5-transcribe") ?: "gemini-3.5-transcribe"
            val model = when (rawModel.trim()) {
                "gemini-3.5", "3.5", "gemini-3.6", "3.6" -> "gemini-3.5-transcribe"
                "gemini-2.0", "2.0" -> "gemini-2.0-flash"
                else -> rawModel.trim()
            }
            if (apiKey.isBlank()) {
                errorMessage = "Error: Gemini API Key is missing. Please set your key in Engine settings."
            } else {
                try {
                    Log.d("VoiceAccessibility", "Transcribing with Google Gemini model: $model")
                    val provider = com.velavoice.sdk.GeminiTranscriptionProvider(rawModel = model)
                    rawTranscript = provider.transcribe(audioBytes, apiKey)
                } catch (e: Exception) {
                    e.printStackTrace()
                    errorMessage = "Gemini Error: ${e.message}"
                }
            }
        } else if (resolvedMode == "groq" || resolvedMode == "openai" || resolvedMode == "custom") {
            var apiKey = if (resolvedMode == "groq") {
                prefs.getString("groqApiKey", "") ?: prefs.getString("vela_groq_api_key", "") ?: ""
            } else if (resolvedMode == "custom") {
                prefs.getString("customApiKey", "") ?: prefs.getString("vela_custom_api_key", "") ?: ""
            } else {
                prefs.getString("openaiApiKey", "") ?: prefs.getString("vela_openai_api_key", "") ?: ""
            }

            var model = if (resolvedMode == "groq") {
                prefs.getString("groqModel", "whisper-large-v3") ?: "whisper-large-v3"
            } else if (resolvedMode == "custom") {
                prefs.getString("customModel", "whisper-1") ?: "whisper-1"
            } else {
                prefs.getString("openaiModel", "whisper-1") ?: "whisper-1"
            }

            var endpoint = if (resolvedMode == "groq") {
                "https://api.groq.com/openai/v1"
            } else if (resolvedMode == "custom") {
                prefs.getString("customEndpoint", "https://api.openai.com/v1") ?: "https://api.openai.com/v1"
            } else {
                prefs.getString("openaiEndpoint", "https://api.openai.com/v1") ?: "https://api.openai.com/v1"
            }

            // Cross-lookup from keyboard preferences if empty
            if (apiKey.isBlank()) {
                try {
                    val keyboardContext = this@VoiceAccessibilityService.createPackageContext(
                        "helium314.keyboard",
                        Context.CONTEXT_IGNORE_SECURITY
                    )
                    val keyboardPrefs = keyboardContext.getSharedPreferences(
                        "helium314.keyboard_preferences",
                        Context.MODE_PRIVATE
                    )
                    if (resolvedMode == "groq") {
                        apiKey = keyboardPrefs.getString("vela_groq_api_key", "") ?: ""
                        val kModel = keyboardPrefs.getString("vela_groq_model", "") ?: ""
                        if (kModel.isNotBlank()) model = kModel
                    } else if (resolvedMode == "custom") {
                        apiKey = keyboardPrefs.getString("vela_custom_api_key", "") ?: ""
                        val kModel = keyboardPrefs.getString("vela_custom_model", "") ?: ""
                        if (kModel.isNotBlank()) model = kModel
                        val kEndpoint = keyboardPrefs.getString("vela_custom_endpoint", "") ?: ""
                        if (kEndpoint.isNotBlank()) endpoint = kEndpoint
                    } else {
                        apiKey = keyboardPrefs.getString("vela_openai_api_key", "") ?: ""
                        val kModel = keyboardPrefs.getString("vela_openai_model", "") ?: ""
                        if (kModel.isNotBlank()) model = kModel
                        val kEndpoint = keyboardPrefs.getString("vela_openai_endpoint", "") ?: ""
                        if (kEndpoint.isNotBlank()) endpoint = kEndpoint
                    }
                } catch (ignored: Exception) {
                }
            }

            if (apiKey.isBlank()) {
                errorMessage = "Error: API Key is missing for $resolvedMode"
            } else {
                try {
                    rawTranscript = transcribeWithApi(audioBytes, resolvedMode, apiKey, model, endpoint)
                } catch (e: Exception) {
                    e.printStackTrace()
                    errorMessage = "API Error: ${e.message}"
                }
            }
        } else {
            val whisperPath = getWhisperModelPath(this@VoiceAccessibilityService)
            if (whisperPath != null) {
                // Cached engine (ticket #101): one whisper_init per service
                // lifetime, freed exactly once in onDestroy — never per capture.
                val whisper = acquireWhisperEngine(whisperPath)
                if (whisper != null) {
                    rawTranscript = whisper.transcribe(audioBytes)
                }
            } else {
                // F13 (map #212 #244): no local model must surface the
                // streaming path's missing-model error state — the old canned
                // demo strings were inserted into the user's field AND saved
                // as if they were a real transcription. Insert and persist
                // nothing: errorMessage flows to statusText, rawTranscript
                // stays empty so the cleaner, insert and save gates all skip.
                errorMessage = missingModelMessage
            }
        }

            val finalTranscript = if (rawTranscript.isNotEmpty()) {
                val useLlm = prefs.getBoolean("useLlmCleaner", false)
                val llmPath = getLlmModelPath(this@VoiceAccessibilityService)
                val personalDictionary = createPersonalDictionary()
                val dictionaryKeywords = createDictionaryKeywords()
                val cleaner = TextCleaner.getOrCreate(CleanerConfig(
                    useLlm = PrivacyGuard.shouldEnableLlmCleaner(useLlm, sensitiveAtStop),
                    llmModelPath = llmPath,
                    personalDictionary = personalDictionary,
                    dictionaryKeywords = dictionaryKeywords
                ))
                cleaner.clean(rawTranscript, privacySensitive = sensitiveAtStop)
            } else {
                rawTranscript
            }

        // Stale batch completion (map #130 PR #138 fix): the session moved on
        // while this transcription ran — never save or insert a dead session's
        // transcript under the new one. Fail-closed: discard.
        if (sessionIdAtStop != streamingSessionId) return@Thread
        // Auto-save — never persist transcripts of privacy-sensitive fields.
        // Gate on the verdict captured at stop, not the live flag.
        if (!sensitiveAtStop && rawTranscript.isNotEmpty()) {
            val durationMs = ((audioBytes.size / 2) / 16L)
            TranscriptionStorage.save(
                this@VoiceAccessibilityService,
                raw = rawTranscript,
                cleaned = finalTranscript,
                durationMs = durationMs,
                audioBytes = audioBytes,
                privacySensitive = sensitiveAtStop
            )
        }

        Handler(Looper.getMainLooper()).post {
            // Stale batch insert (map #130 PR #138 fix): a newer session may
            // have started after the save gate — never insert dead text.
            if (sessionIdAtStop != streamingSessionId) return@post
            if (errorMessage != null) {
                statusText.text = errorMessage
            } else {
                if (finalTranscript.isNotEmpty()) {
                    insertText(finalTranscript, sensitiveAtStop)
                }
                statusText.text = "Ready"
            }
            controlPane.visibility = View.GONE
            controlPaneVisible = false

            val density = resources.displayMetrics.density
            val micColor = Color.parseColor("#a6e3a1")
            micButton.background = createCapsuleDrawable(micColor, 100f * density)
        }
    }).start()
    }

    private fun insertText(text: String, privacySensitive: Boolean) {
        // Defence in depth (map #105 ticket #109): sanitize the transcript at
        // the insert boundary — a NUL or lone surrogate must never reach the
        // field. Sanitized-to-blank is a no-op (shared #106 gate).
        val clean = sanitizeForInsertion(text)
        if (!shouldCommitTranscript(clean)) return
        // Re-validate the target immediately before acting: a stale or
        // moved target is a clean no-op (resolveFreshInsertionTarget).
        val targetNode = resolveFreshInsertionTarget() ?: return
        if (privacySensitive) {
            // Never place dictated text on the clipboard. Dispatch ACTION_SET_TEXT —
            // assigning .text would only mutate this local node wrapper, not the app.
            // Explicit splice-replace semantics: existing content is preserved
            // and the transcript appended, never a blind whole-field replace.
            if (!nodeSupportsAction(targetNode, AccessibilityNodeInfo.ACTION_SET_TEXT)) {
                Log.w("VoiceAccessibility", "ACTION_SET_TEXT unsupported by target app")
                return
            }
            try {
                val existing = targetNode.text?.toString() ?: ""
                val arguments = Bundle()
                arguments.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    existing + clean
                )
                if (!targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                    Log.w("VoiceAccessibility", "ACTION_SET_TEXT refused by target app")
                }
            } catch (e: Exception) {
                // Password fields may refuse accessibility writes; never fall back to
                // the clipboard for sensitive text.
                Log.e("VoiceAccessibility", "Direct insert refused: ${e.javaClass.simpleName}")
            }
            return
        }
        // Cursor-insert path (ACTION_PASTE) for non-sensitive batch text.
        // F12: Restore previous clipboard content around ACTION_PASTE so that
        // transcript insertion preserves prior clips and does not linger on the clipboard.
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val canSafelyPreserveClip = com.velavoice.sdk.canReadPrimaryClip(clipboard)

        if (nodeSupportsAction(targetNode, AccessibilityNodeInfo.ACTION_SET_TEXT) &&
            (!canSafelyPreserveClip || !nodeSupportsAction(targetNode, AccessibilityNodeInfo.ACTION_PASTE))
        ) {
            // Prefer direct SET_TEXT splice if clipboard cannot be safely read/preserved
            try {
                val existing = targetNode.text?.toString() ?: ""
                val arguments = Bundle()
                arguments.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    existing + clean
                )
                if (!targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                    Log.w("VoiceAccessibility", "ACTION_SET_TEXT refused by target app")
                }
            } catch (e: Exception) {
                Log.e("VoiceAccessibility", "Direct insert refused: ${e.javaClass.simpleName}")
            }
        } else if (nodeSupportsAction(targetNode, AccessibilityNodeInfo.ACTION_PASTE)) {
            if (!canSafelyPreserveClip) {
                Log.w("VoiceAccessibility", "Target supports only PASTE but clipboard cannot be safely preserved; dropping write to protect user clipboard")
                return
            }
            val clip = ClipData.newPlainText("transcription", clean)
            performWithClipboardRestore(clipboard, clip) {
                if (!targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    Log.w("VoiceAccessibility", "ACTION_PASTE refused by target app")
                }
            }
        } else if (nodeSupportsAction(targetNode, AccessibilityNodeInfo.ACTION_SET_TEXT)) {
            // Fallback with explicit splice-replace semantics (existing + transcript).
            try {
                val existing = targetNode.text?.toString() ?: ""
                val arguments = Bundle()
                arguments.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    existing + clean
                )
                if (!targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                    Log.w("VoiceAccessibility", "ACTION_SET_TEXT refused by target app")
                }
            } catch (e: Exception) {
                Log.e("VoiceAccessibility", "Direct insert refused: ${e.javaClass.simpleName}")
            }
        } else {
            Log.w("VoiceAccessibility", "Target supports neither PASTE nor SET_TEXT; dropping write")
        }
    }

    private fun findEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findEditableNode(child)
            if (result != null) return result
        }
        return null
    }

    /**
     * Insertion-target identity helpers (map #105 ticket #109).
     *
     * API note: there is no ACTION_INSERT_TEXT on AccessibilityNodeInfo —
     * ACTION_SET_TEXT (1 << 21, the largest action) is the only direct-write
     * action. The service therefore prefers cursor-insert semantics
     * (ACTION_PASTE, non-sensitive batch text only — sensitive text never
     * touches the clipboard) and dispatches ACTION_SET_TEXT solely with
     * explicit splice-replace semantics owned by the shared [TextCommitter]
     * span (streaming paths + sensitive batch), never as a blind whole-field
     * replace. Support is verified via the node's action list before acting.
     */
    private fun insertionTargetOf(node: AccessibilityNodeInfo): InsertionTarget =
        InsertionTarget(
            windowId = node.windowId,
            viewIdResourceName = node.viewIdResourceName,
            packageName = node.packageName?.toString().orEmpty()
        )

    /** Snapshot the focused field's node id when a session starts. */
    private fun captureSessionTarget() {
        sessionTarget = try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { insertionTargetOf(it) }
        } catch (e: Exception) {
            null
        }
    }

    private fun nodeSupportsAction(node: AccessibilityNodeInfo, action: Int): Boolean =
        node.actionList?.any { it.id == action } == true

    /**
     * Re-resolve and re-validate the insertion target immediately before
     * acting (map #105 ticket #109): fresh focus lookup (never a cached
     * handle), [AccessibilityNodeInfo.refresh] freshness, still editable,
     * and node-id equality against the session-start snapshot. Any failure
     * is a clean no-op (null) — stale/disappeared nodes never receive text.
     */
    private fun resolveFreshInsertionTarget(): AccessibilityNodeInfo? {
        val target = try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: rootInActiveWindow?.let { findEditableNode(it) }
        } catch (e: Exception) {
            null
        } ?: return null
        if (!try { target.refresh() } catch (e: Exception) { false }) return null
        if (!target.isEditable) return null
        if (!shouldInsertIntoTarget(sessionTarget, insertionTargetOf(target))) {
            Log.w("VoiceAccessibility", "Insertion target changed mid-capture; dropping write")
            return null
        }
        return target
    }

    private fun findDatabaseFile(context: Context): File? {
        val paths = listOf(
            context.getDatabasePath("models.db"),
            File(context.filesDir, "SQLite/models.db"),
            File(context.filesDir, "databases/models.db")
        )
        for (path in paths) {
            if (path != null && path.exists()) {
                return path
            }
        }
        return null
    }

    /**
     * Cached whisper model path (ticket #101): one models.db resolution per service
     * lifetime. A NULL resolution is never cached as final (review blocker 1): if the
     * model has not downloaded yet, the next call re-queries so a later download is
     * picked up without toggling the service. Only a non-null path whose file still
     * exists is served from the cache.
     */
    private fun getWhisperModelPath(context: Context): String? {
        if (whisperModelPathResolved) {
            val cached = cachedWhisperModelPath
            if (cached != null && File(cached).exists()) return cached
        }
        val path = queryWhisperModelPath(context)
        cachedWhisperModelPath = path
        whisperModelPathResolved = path != null
        return path
    }

    /** Cached LLM model path (ticket #101): same null-safe contract as [getWhisperModelPath]. */
    private fun getLlmModelPath(context: Context): String? {
        if (llmModelPathResolved) {
            val cached = cachedLlmModelPath
            if (cached != null && File(cached).exists()) return cached
        }
        val path = queryLlmModelPath(context)
        cachedLlmModelPath = path
        llmModelPathResolved = path != null
        return path
    }

    /**
     * One cached local engine per service lifetime (ticket #101): the batch
     * path used to whisper_init + free a tens-of-MB mmap per capture. Freed
     * exactly once via [freeWhisperEngine]; a model-path change frees the old
     * engine before building the new one. Construction failures return null.
     *
     * @Synchronized (review blocker 3): stopRecording's completion runs on raw
     * Thread bodies, so two concurrent captures could otherwise both construct
     * a ~40MB native engine and overwrite one reference without free().
     * [freeWhisperEngine] shares this same monitor, so onDestroy can never free
     * an engine while an acquire is mid-flight.
     */
    @Synchronized
    private fun acquireWhisperEngine(path: String): WhisperEngine? {
        cachedWhisperEngine?.let { existing ->
            if (cachedWhisperEnginePath == path) return existing
            runCatching { existing.free() }
            cachedWhisperEngine = null
            cachedWhisperEnginePath = null
        }
        return try {
            WhisperEngine(WhisperConfig(path)).also {
                cachedWhisperEngine = it
                cachedWhisperEnginePath = path
            }
        } catch (e: Exception) {
            Log.e("VoiceAccessibility", "Whisper engine init failed: ${e.message}")
            null
        }
    }

    /**
     * Free the cached engine under the SAME lock as [acquireWhisperEngine]
     * (review blocker 3): the teardown can never free an engine mid-acquire.
     */
    @Synchronized
    private fun freeWhisperEngine() {
        cachedWhisperEngine?.let { engine -> runCatching { engine.free() } }
        cachedWhisperEngine = null
        cachedWhisperEnginePath = null
    }

    private fun queryWhisperModelPath(context: Context): String? {
        val dbFile = findDatabaseFile(context) ?: return null
        var db: SQLiteDatabase? = null
        var path: String? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            // Ticket 806 (map #290) + CodeRabbit round-1: query every whisper
            // registry id in registry order — hard-coding 'whisper-tiny-en'
            // missed other completed whisper variants (whisper-base-en etc.).
            for (id in ModelRegistry.whisperModelIds()) {
                db.rawQuery("SELECT path FROM models WHERE (id = ? OR name = ?) AND status = 'completed' LIMIT 1", arrayOf(id, id)).use { cursor ->
                    if (cursor.moveToFirst()) {
                        path = cursor.getString(0)
                    }
                }
                if (path != null) return path
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            db?.close()
        }
        return path
    }

    private fun queryLlmModelPath(context: Context): String? {
        val dbFile = findDatabaseFile(context) ?: return null
        var db: SQLiteDatabase? = null
        var path: String? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            db.rawQuery("SELECT path FROM models WHERE (id = 'cleaner-llama-3b' OR name = 'cleaner-llama-3b') AND status = 'completed' LIMIT 1", null).use { cursor ->
                if (cursor.moveToFirst()) {
                    path = cursor.getString(0)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            db?.close()
        }
        return path
    }

    private fun pcmToWav(pcmBytes: ByteArray, sampleRate: Int = 16000): ByteArray {
        val totalSize = 36 + pcmBytes.size
        val byteRate = sampleRate * 2
        val header = ByteArray(44)
        
        header[0] = 'R'.toByte()
        header[1] = 'I'.toByte()
        header[2] = 'F'.toByte()
        header[3] = 'F'.toByte()
        header[4] = (totalSize and 0xff).toByte()
        header[5] = ((totalSize shr 8) and 0xff).toByte()
        header[6] = ((totalSize shr 16) and 0xff).toByte()
        header[7] = ((totalSize shr 24) and 0xff).toByte()
        header[8] = 'W'.toByte()
        header[9] = 'A'.toByte()
        header[10] = 'V'.toByte()
        header[11] = 'E'.toByte()
        
        header[12] = 'f'.toByte()
        header[13] = 'm'.toByte()
        header[14] = 't'.toByte()
        header[15] = ' '.toByte()
        header[16] = 16
        header[17] = 0
        header[18] = 0
        header[19] = 0
        header[20] = 1
        header[21] = 0
        header[22] = 1
        header[23] = 0
        header[24] = (sampleRate and 0xff).toByte()
        header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte()
        header[27] = ((sampleRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte()
        header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte()
        header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = 2
        header[33] = 0
        header[34] = 16
        header[35] = 0
        
        header[36] = 'd'.toByte()
        header[37] = 'a'.toByte()
        header[38] = 't'.toByte()
        header[39] = 'a'.toByte()
        header[40] = (pcmBytes.size and 0xff).toByte()
        header[41] = ((pcmBytes.size shr 8) and 0xff).toByte()
        header[42] = ((pcmBytes.size shr 16) and 0xff).toByte()
        header[43] = ((pcmBytes.size shr 24) and 0xff).toByte()
        
        val wavBytes = ByteArray(44 + pcmBytes.size)
        System.arraycopy(header, 0, wavBytes, 0, 44)
        System.arraycopy(pcmBytes, 0, wavBytes, 44, pcmBytes.size)
        return wavBytes
    }

    private fun transcribeWithApi(
        audioBytes: ByteArray,
        mode: String,
        apiKey: String,
        model: String,
        endpoint: String? = null
    ): String {
        val wavBytes = pcmToWav(audioBytes)
        val urlString = when (mode) {
            "groq" -> "https://api.groq.com/openai/v1/audio/transcriptions"
            "openai", "custom" -> {
                val base = if (endpoint.isNullOrBlank()) "https://api.openai.com/v1" else endpoint.trim().removeSuffix("/")
                if (base.endsWith("/audio/transcriptions")) base else "$base/audio/transcriptions"
            }
            else -> return ""
        }
        
        val boundary = "Boundary-" + System.currentTimeMillis()
        val LINE_FEED = "\r\n"
        
        val url = java.net.URL(urlString)
        val conn = url.openConnection() as java.net.HttpURLConnection
        conn.useCaches = false
        conn.doOutput = true
        conn.doInput = true
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        conn.setRequestProperty("Authorization", "Bearer $apiKey")
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        
        val outputStream = conn.outputStream
        val writer = java.io.PrintWriter(outputStream.writer(), true)
        
        writer.append("--$boundary").append(LINE_FEED)
        writer.append("Content-Disposition: form-data; name=\"model\"").append(LINE_FEED)
        writer.append(LINE_FEED)
        writer.append(model).append(LINE_FEED)
        writer.flush()
        
        writer.append("--$boundary").append(LINE_FEED)
        writer.append("Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"").append(LINE_FEED)
        writer.append("Content-Type: audio/wav").append(LINE_FEED)
        writer.append(LINE_FEED)
        writer.flush()
        
        outputStream.write(wavBytes)
        outputStream.flush()
        
        writer.append(LINE_FEED)
        writer.append("--$boundary--").append(LINE_FEED)
        writer.flush()
        writer.close()
        
        val responseCode = conn.responseCode
        if (responseCode == java.net.HttpURLConnection.HTTP_OK) {
            val reader = conn.inputStream.bufferedReader()
            val response = reader.readText()
            reader.close()
            val json = org.json.JSONObject(response)
            return json.optString("text", "")
        } else {
            val errorReader = conn.errorStream?.bufferedReader()
            val rawError = errorReader?.readText() ?: "Unknown error"
            errorReader?.close()
            val sanitized = sanitizeApiErrorBody(rawError)
            throw Exception("API Error $responseCode: $sanitized")
        }
    }

    // ──────────────────────────────────────────────
    // Streaming Transcription
    // ──────────────────────────────────────────────

    private fun loadStreamingPreferences() {
        val prefs = getSharedPreferences("com.velavoice.app_preferences", Context.MODE_PRIVATE)
        streamingMode = prefs.getString("streamingMode", "instant") ?: "instant"
        transcriptionMode = prefs.getString("transcriptionMode", "local") ?: "local"
    }

    private fun startStreamingTranscription() {
        if (isStreaming) return
        loadStreamingPreferences()
        refreshSessionPrivacySensitive()
        captureSessionTarget()
        streamingCancelled = false
        streamingSessionId++

        if (streamingMode == "instant") {
            // Fall back to batch mode
            startRecording()
            return
        }

        isStreaming = true
        textCommitter.reset()

        val whisperPath = getWhisperModelPath(this@VoiceAccessibilityService)
        if (whisperPath == null) {
            statusText.text = missingModelMessage
            isStreaming = false
            return
        }

        // Route streaming through the single gated emit path (map #130 ticket
        // #132): start() force-selects local for sensitive sessions and
        // dispatchEmit() refuses cloud uploads, so local-only stays local-only
        // (no cloud mode introduced). The pipeline owns mic capture, VAD and
        // waveform amplitude — no raw transcriber.emit here.
        val pipeline = StreamingPipeline.Builder(this)
            .whisperModelPath(whisperPath)
            .privacySensitive(sessionPrivacySensitive)
            .build()
        pipeline.setCallback(createStreamingCallback())
        pipeline.start(
            "local",
            StreamConfig(
                modelPath = whisperPath,
                chunkDurationMs = 3000,
                windowDurationMs = 15000,
                overlapMs = 1500,
                resetIntervalMs = 30000,
                useVad = true,
                vadThreshold = 0.02f,
                privacySensitive = sessionPrivacySensitive
            )
        )
        streamingPipeline = pipeline

        controlPane.visibility = View.VISIBLE
        // New meter session (ticket #113): first bar posts immediately and
        // hidden-drop lifts.
        amplitudeCoalescer.reset()
        controlPaneVisible = true
        statusText.text = "Streaming..."
    }

    private fun stopStreamingTranscription() {
        if (!isStreaming) return
        isStreaming = false

        // Single canonical final: pipeline.stop() -> onFinal does the one
        // clean+write (final TextCleaner pass + composer-baseline insert +
        // gated save). No premature remaining-text insert here (double-final).
        streamingPipeline?.stop()
        streamingPipeline?.release()
        streamingPipeline = null

        Handler(Looper.getMainLooper()).post {
            statusText.text = "Ready"
            controlPane.visibility = View.GONE
            controlPaneVisible = false
            val density = resources.displayMetrics.density
            val micColor = Color.parseColor("#a6e3a1")
            micButton.background = createCapsuleDrawable(micColor, 100f * density)
        }
    }

    private fun createStreamingCallback(): StreamingTranscriptionCallback {
        return object : StreamingTranscriptionCallback {
            override fun onRevisionMarker(marker: RevisionMarker) {
                if (streamingCancelled) return
                Handler(Looper.getMainLooper()).post {
                    when (marker.type) {
                        "partial" -> {
                            // Live partial insert through the shared committer:
                            // replaces the owned span, never appends.
                            insertStreamingPartial(marker)
                            statusText.text = marker.text
                        }
                        "commit" -> {
                            // No field rewrite: the segment is already visible
                            // via the partial inserts above, and the final
                            // commitFinal() replaces the owned span exactly
                            // once. Rewriting here would re-append it.
                        }
                    }
                }
            }

            override fun onFinal(text: String) {
                // Aborted session (privacy flip): discard the tail — no insert, no save.
                if (streamingCancelled) return
                if (text.isBlank()) return
                // Bind the queued cleanup to THIS session + verdict (map #130 PR
                // #137 fix): capture before enqueueing, because a newer
                // non-sensitive session can reset sessionPrivacySensitive and
                // bump streamingSessionId while the executor and the main-thread
                // post are still pending. Reading the live flag inside the task
                // let a sensitive final be cleaned by the on-device ONNX model
                // and inserted/saved under the new session.
                val sessionId = streamingSessionId
                val sensitiveAtFinal = sessionPrivacySensitive
                // Final TextCleaner pass (map #130 ticket #132): parity with the
                // batch path and VelaStreamingSession.runCleanup. Cleanup runs
                // off the main thread (ONNX model load must not block UI);
                // insertion stays on main so the composer baseline is exact.
                // Single-thread executor (no per-final Thread churn).
                streamingCleanupExecutor.execute {
                    val cleaned = cleanStreamingFinalText(text, sensitiveAtFinal)
                    Handler(Looper.getMainLooper()).post {
                        // Stale completion (map #130 PR #137 fix): the session id
                        // moved on, so this final belongs to a dead session —
                        // never insert it or save it under the new one.
                        if (sessionId != streamingSessionId) return@post
                        // Cleanup race (map #130 ticket #133 fix): cancel may land
                        // during the background clean — recheck cancelled on main
                        // before insert/save so the aborted tail stays discarded.
                        if (!streamingCancelled && cleaned.isNotBlank()) {
                            insertStreamingFinal(cleaned)
                        }
                        // Auto-save — never persist sensitive-field transcripts.
                        // Gate on the verdict captured at onFinal, not the live flag.
                        if (!streamingCancelled && !sensitiveAtFinal) {
                            TranscriptionStorage.save(
                                this@VoiceAccessibilityService,
                                raw = text,
                                cleaned = cleaned,
                                durationMs = 0,
                                privacySensitive = sensitiveAtFinal
                            )
                        }
                    }
                }
            }

            override fun onError(error: VelaException) {
                Handler(Looper.getMainLooper()).post {
                    statusText.text = "Error: ${error.message}"
                }
            }

            override fun onAmplitude(normalized: Float) {
                // Coalesced meter (ticket #113): single shared runnable at
                // ~15 Hz, dropped while hidden.
                if (amplitudeCoalescer.offer(normalized, SystemClock.uptimeMillis(), controlPaneVisible)) {
                    waveformView.post(amplitudeRunnable)
                }
            }
        }
    }

    /**
     * Final TextCleaner pass over streamed text (map #130 ticket #132).
     * Same inputs as the batch path (fillers, personal dictionary, keywords,
     * LLM gated on privacy per #131); falls back to raw text on failure.
     * [privacySensitive] is the verdict captured by the caller for THIS
     * session (map #130 PR #137 fix) — never the live service flag, which a
     * newer session may already have reset.
     */
    private fun cleanStreamingFinalText(raw: String, privacySensitive: Boolean): String {
        return try {
            buildStreamingFinalCleaner(privacySensitive).clean(raw, privacySensitive = privacySensitive)
        } catch (e: Exception) {
            Log.e("VoiceAccessibility", "Streaming final cleanup failed, keeping raw text", e)
            raw
        }
    }

    private fun buildStreamingFinalCleaner(privacySensitive: Boolean): TextCleaner {
        val prefs = getSharedPreferences("com.velavoice.app_preferences", Context.MODE_PRIVATE)
        val useLlm = prefs.getBoolean("useLlmCleaner", false)
        return TextCleaner.getOrCreate(CleanerConfig(
            useLlm = PrivacyGuard.shouldEnableLlmCleaner(useLlm, privacySensitive),
            llmModelPath = getLlmModelPath(this),
            personalDictionary = createPersonalDictionary(),
            dictionaryKeywords = createDictionaryKeywords()
        ))
    }

    /** Shared by the batch and streaming-final cleaner constructions. */
    private fun createPersonalDictionary(): PersonalDictionary {
        return object : PersonalDictionary {
            override fun getEntries(): List<Pair<String, String>> {
                val dbFile = findDatabaseFile(this@VoiceAccessibilityService) ?: return emptyList()
                val entries = mutableListOf<Pair<String, String>>()
                var db: SQLiteDatabase? = null
                try {
                    val handle = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                    db = handle
                    handle.rawQuery(
                        "SELECT original_word, replacement FROM personal_dictionary ORDER BY priority DESC, original_word ASC",
                        null
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            do {
                                val original = cursor.getString(0)
                                val replacement = cursor.getString(1)
                                if (original.isNotEmpty()) {
                                    entries.add(Pair(original, replacement))
                                }
                            } while (cursor.moveToNext())
                        }
                    }
                } catch (e: Exception) {
                    Log.e("VoiceAccessibility", "Error loading personal dictionary: ${e.message}")
                } finally {
                    db?.close()
                }
                return entries
            }
        }
    }

    /** Shared by the batch and streaming-final cleaner constructions. */
    private fun createDictionaryKeywords(): DictionaryKeywords {
        return object : DictionaryKeywords {
            override fun getKeywords(): List<String> {
                val dbFile = findDatabaseFile(this@VoiceAccessibilityService) ?: return emptyList()
                val keywords = mutableListOf<String>()
                var db: SQLiteDatabase? = null
                try {
                    val handle = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                    db = handle
                    handle.rawQuery(
                        "SELECT keyword FROM dictionary_keywords ORDER BY keyword ASC",
                        null
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            do {
                                val keyword = cursor.getString(0)
                                if (keyword.isNotEmpty()) {
                                    keywords.add(keyword)
                                }
                            } while (cursor.moveToNext())
                        }
                    }
                } catch (e: Exception) {
                    Log.e("VoiceAccessibility", "Error loading dictionary keywords: ${e.message}")
                } finally {
                    db?.close()
                }
                return keywords
            }
        }
    }

    /**
     * Streaming partial insert through the shared committer (map #105 ticket
     * #107): a re-emitted partial replaces its own owned span instead of
     * appending a duplicate, and user-typed text outside the span survives.
     * The target node is re-resolved on every write — focus may have moved
     * mid-stream, and a stale node handle must never receive the text.
     */
    private fun insertStreamingPartial(marker: RevisionMarker) {
        // Revalidate the target immediately before acting: FOCUS_INPUT now,
        // editable fallback next, freshness + session node-id check inside.
        // No cached node is ever written; stale/disappeared targets no-op.
        val targetNode = resolveFreshInsertionTarget() ?: return
        if (!nodeSupportsAction(targetNode, AccessibilityNodeInfo.ACTION_SET_TEXT)) {
            Log.w("VoiceAccessibility", "ACTION_SET_TEXT unsupported by target app")
            return
        }
        val currentText = targetNode.text?.toString() ?: ""
        // Sanitize the marker text BEFORE composing so the committer's owned
        // span tracks exactly what reaches the field (map #105 ticket #109).
        val cleanMarker = marker.copy(text = sanitizeForInsertion(marker.text))
        val composed = textCommitter.applyPartial(cleanMarker, currentText)
        // Stale/duplicate revision: the committer returns the field unchanged.
        if (composed == currentText) return
        val arguments = Bundle()
        arguments.putCharSequence(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
            composed
        )
        if (!targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
            Log.w("VoiceAccessibility", "ACTION_SET_TEXT refused by target app")
        }
    }

    /**
     * Streaming final insert through the shared committer (map #105 ticket
     * #107): replaces only the owned span — never current + final, never a
     * clipboard paste on top of streamed partials (which duplicates everything
     * already streamed). Never touches the clipboard, so sensitive text stays
     * off it too. Blank finals are a no-op via the committer's shared #106
     * gate (the field is returned unchanged and no write is dispatched).
     */
    private fun insertStreamingFinal(text: String) {
        // Same per-write target revalidation as the partial path.
        val targetNode = resolveFreshInsertionTarget() ?: return
        if (!nodeSupportsAction(targetNode, AccessibilityNodeInfo.ACTION_SET_TEXT)) {
            Log.w("VoiceAccessibility", "ACTION_SET_TEXT unsupported by target app")
            return
        }
        // Capture the pre-streaming baseline on the FIRST write: interim
        // partials rewrite the field, so a later final must not treat that
        // partial content as pre-existing text (OCR duplication finding).
        val currentText = targetNode.text?.toString() ?: ""
        // Sanitize at the insert boundary (map #105 ticket #109); a
        // sanitized-to-blank final no-ops via the committer's #106 gate.
        val composed = textCommitter.commitFinal(sanitizeForInsertion(text), currentText)
        if (composed == currentText) return
        try {
            val arguments = Bundle()
            arguments.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                composed
            )
            if (!targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                Log.w("VoiceAccessibility", "ACTION_SET_TEXT refused by target app")
            }
        } catch (e: Exception) {
            Log.e("VoiceAccessibility", "Direct insert refused: ${e.javaClass.simpleName}")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRecording = false
        isStreaming = false
        audioRecord?.release()
        streamingPipeline?.release()
        streamingPipeline = null
        streamingCleanupExecutor.shutdownNow()
        // Ticket #101: release the cached engine exactly once (under the acquire
        // lock — review blocker 3) and invalidate every model-path cache.
        freeWhisperEngine()
        cachedWhisperModelPath = null
        whisperModelPathResolved = false
        cachedLlmModelPath = null
        llmModelPathResolved = false
        TextCleaner.clearCache()
        stopScreenReading()
        readHandler.removeCallbacksAndMessages(null)
        speaker?.release()
        speaker = null
        floatingLayout?.let {
            windowManager?.removeView(it)
        }
    }

    private companion object {
        const val MAX_SCROLLS = 200
        const val MAX_EMPTY_SCROLLS = 2
        const val SCROLL_SETTLE_MS = 1200L
        const val CONTENT_CHANGE_DEBOUNCE_MS = 250L
        const val MAX_SPOKEN_MEMORY = 120
    }
}
