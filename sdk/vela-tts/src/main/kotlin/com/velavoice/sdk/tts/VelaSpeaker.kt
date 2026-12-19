package com.velavoice.sdk.tts

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * On-device text-to-speech facade over the Android [TextToSpeech] API.
 *
 * - Offline by default: network-requiring voices are filtered out unless
 *   [TtsConfig.allowNetworkVoices] is set (privacy-first, same spirit as the
 *   transcriber's local-only default).
 * - Long text is chunked by [TextChunker]; chunks are queued in order.
 * - Init is asynchronous: use [withReady] instead of assuming the engine is
 *   usable right after construction.
 * - Call [release] when the owning component dies (service `onDestroy`,
 *   React Native module `invalidate`).
 */
class VelaSpeaker(
    context: Context,
    private val config: TtsConfig = TtsConfig()
) : TextToSpeech.OnInitListener {

    enum class State { INITIALIZING, READY, FAILED, RELEASED }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val initWaiters = mutableListOf<(Boolean) -> Unit>()
    private val pendingUtterances = AtomicInteger(0)
    private val utteranceCounter = AtomicInteger(0)
    private val sessionId = UUID.randomUUID().toString().substring(0, 8)

    @Volatile
    var state: State = State.INITIALIZING
        private set

    @Volatile
    var listener: SpeakerListener? = null

    private var tts: TextToSpeech? = null
    private var initStatus: Int = -1

    @Volatile
    private var selectedVoiceName: String? = null

    @Volatile
    private var speechRate: Float = config.speechRate.coerceIn(MIN_RATE, MAX_RATE)

    @Volatile
    private var pitch: Float = config.pitch.coerceIn(MIN_PITCH, MAX_PITCH)

    /**
     * Runs [callback] once the engine is ready (or immediately with `false`
     * when it can never become ready). Safe from any thread.
     */
    fun withReady(callback: (Boolean) -> Unit) {
        synchronized(lock) {
            when (state) {
                State.READY -> Unit
                State.INITIALIZING -> {
                    initWaiters.add(callback)
                    ensureEngineLocked()
                    return
                }
                else -> Unit
            }
        }
        callback(state == State.READY)
    }

    /** Offline (or all, when opted in) voices exposed by the current engine. */
    fun availableVoices(): List<SpeakerVoice> {
        val engine = tts ?: return emptyList()
        if (state != State.READY) return emptyList()
        return VoiceCatalog.selectable(
            readVoices(engine).map { it.toSpeakerVoice() },
            config.allowNetworkVoices
        )
    }

    /** Name of the voice currently selected, if any. */
    fun currentVoiceName(): String? = selectedVoiceName

    /**
     * Selects a voice by name. Network-requiring voices are refused unless
     * [TtsConfig.allowNetworkVoices] is set.
     */
    fun setVoice(name: String): Boolean {
        val engine = tts ?: return false
        if (state != State.READY) return false
        val voice = readVoices(engine).firstOrNull { it.name == name } ?: return false
        if (voice.isNetworkConnectionRequired && !config.allowNetworkVoices) return false
        if (engine.setVoice(voice) != TextToSpeech.SUCCESS) return false
        selectedVoiceName = name
        return true
    }

    /** Queues [text] for speaking. Returns false when nothing could be queued. */
    fun speak(text: String): Boolean {
        val engine = tts ?: return false
        if (state != State.READY) return false
        val chunks = TextChunker.chunk(text, config.maxChunkChars)
        if (chunks.isEmpty()) return false

        val idleBefore = pendingUtterances.get() == 0
        var queued = 0
        chunks.forEachIndexed { index, chunk ->
            val utteranceId = "$sessionId-${utteranceCounter.incrementAndGet()}"
            pendingUtterances.incrementAndGet()
            val queueMode = if (index == 0 && idleBefore) {
                TextToSpeech.QUEUE_FLUSH
            } else {
                TextToSpeech.QUEUE_ADD
            }
            val result = engine.speak(chunk, queueMode, null, utteranceId)
            if (result == TextToSpeech.SUCCESS) {
                queued++
            } else {
                pendingUtterances.decrementAndGet()
            }
        }
        return queued > 0
    }

    /** Stops playback and drops the queue. No completion callback fires. */
    fun stop() {
        pendingUtterances.set(0)
        try {
            tts?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "stop failed", e)
        }
    }

    fun isSpeaking(): Boolean = pendingUtterances.get() > 0

    fun setSpeechRate(rate: Float) {
        speechRate = rate.coerceIn(MIN_RATE, MAX_RATE)
        tts?.setSpeechRate(speechRate)
    }

    fun setPitch(value: Float) {
        pitch = value.coerceIn(MIN_PITCH, MAX_PITCH)
        tts?.setPitch(pitch)
    }

    /** Shuts the engine down. The instance must not be used afterwards. */
    fun release() {
        synchronized(lock) {
            if (state == State.RELEASED) return
            state = State.RELEASED
            initWaiters.clear()
        }
        pendingUtterances.set(0)
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "release failed", e)
        }
        tts = null
    }

    override fun onInit(status: Int) {
        initStatus = status
        val engine = tts
        if (engine != null) {
            finishInit(engine)
        } else {
            // Some environments (Robolectric, certain engines) call onInit
            // synchronously from the TextToSpeech constructor, before the
            // field assignment below can happen. Retry once it is assigned.
            mainHandler.post { tts?.let { finishInit(it) } }
        }
    }

    private fun ensureEngineLocked() {
        if (tts != null || state != State.INITIALIZING) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            createEngineLocked()
        } else {
            mainHandler.post {
                synchronized(lock) {
                    if (tts == null && state == State.INITIALIZING) createEngineLocked()
                }
            }
        }
    }

    private fun createEngineLocked() {
        val engine = TextToSpeech(appContext, this)
        tts = engine
        // Synchronous onInit: finish the setup now that the field is set.
        if (initStatus != -1) finishInit(engine)
    }

    private fun finishInit(engine: TextToSpeech) {
        val waiters: List<(Boolean) -> Unit>
        synchronized(lock) {
            if (state != State.INITIALIZING) return
            if (initStatus != TextToSpeech.SUCCESS) {
                state = State.FAILED
            } else {
                engine.setOnUtteranceProgressListener(progressListener)
                engine.setSpeechRate(speechRate)
                engine.setPitch(pitch)
                config.preferredVoiceName?.let { preferred ->
                    readVoices(engine).firstOrNull { it.name == preferred }?.let { voice ->
                        if (!voice.isNetworkConnectionRequired || config.allowNetworkVoices) {
                            if (engine.setVoice(voice) == TextToSpeech.SUCCESS) {
                                selectedVoiceName = preferred
                            }
                        }
                    }
                }
                state = State.READY
            }
            waiters = initWaiters.toList()
            initWaiters.clear()
        }
        val ready = state == State.READY
        waiters.forEach { it(ready) }
    }

    private fun readVoices(engine: TextToSpeech): Set<Voice> =
        try {
            engine.voices ?: emptySet()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to list voices", e)
            emptySet()
        }

    private fun Voice.toSpeakerVoice(): SpeakerVoice {
        val language = locale.getDisplayName(Locale.getDefault()).ifBlank { locale.toLanguageTag() }
        return SpeakerVoice(
            name = name,
            locale = locale.toLanguageTag(),
            displayName = "$language · ${qualityLabel(quality)}",
            quality = quality,
            latency = latency,
            requiresNetwork = isNetworkConnectionRequired
        )
    }

    private fun qualityLabel(quality: Int): String = when (quality) {
        Voice.QUALITY_VERY_HIGH -> "very high quality"
        Voice.QUALITY_HIGH -> "high quality"
        Voice.QUALITY_NORMAL -> "normal quality"
        Voice.QUALITY_LOW -> "low quality"
        Voice.QUALITY_VERY_LOW -> "very low quality"
        else -> "quality $quality"
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            mainHandler.post { listener?.onSpeakingStarted() }
        }

        override fun onDone(utteranceId: String?) {
            completeOne()
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            mainHandler.post { listener?.onError("TTS error for $utteranceId") }
            completeOne()
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            mainHandler.post { listener?.onError("TTS error $errorCode for $utteranceId") }
            completeOne()
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            completeOne()
        }
    }

    private fun completeOne() {
        while (true) {
            val value = pendingUtterances.get()
            if (value <= 0) {
                pendingUtterances.set(0)
                return
            }
            if (pendingUtterances.compareAndSet(value, value - 1)) {
                if (value - 1 == 0) {
                    mainHandler.post {
                        if (pendingUtterances.get() == 0) listener?.onSpeakingFinished()
                    }
                }
                return
            }
        }
    }

    companion object {
        private const val TAG = "VelaSpeaker"
        private const val MIN_RATE = 0.1f
        private const val MAX_RATE = 3.0f
        private const val MIN_PITCH = 0.5f
        private const val MAX_PITCH = 2.0f
    }
}
