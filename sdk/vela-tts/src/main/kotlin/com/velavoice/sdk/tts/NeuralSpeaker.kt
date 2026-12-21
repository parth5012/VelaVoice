package com.velavoice.sdk.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsZipVoiceModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fully on-device neural TTS backed by sherpa-onnx (VITS/Piper families) and
 * [AudioTrack] playback. No network access: the voice files come from an
 * app-private directory validated by [NeuralTtsConfig.resolvePaths].
 *
 * Synthesis and playback run on one worker thread; [listener] callbacks are
 * posted to the main thread. One utterance batch at a time: [speak] returns
 * false while a batch is still running.
 */
class NeuralSpeaker(private val config: NeuralTtsConfig) {

    @Volatile
    var listener: SpeakerListener? = null

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)

    @Volatile
    private var stopped = false

    @Volatile
    private var released = false

    @Volatile
    private var track: AudioTrack? = null

    private var engine: OfflineTts? = null

    fun speak(text: String): Boolean {
        if (released) return false
        if (!busy.compareAndSet(false, true)) return false
        stopped = false
        val chunks = TextChunker.chunk(text)
        if (chunks.isEmpty()) {
            busy.set(false)
            return false
        }
        executor.execute {
            try {
                val tts = engine()
                for (chunk in chunks) {
                    if (stopped) break
                    val audio = tts.generate(chunk, config.speakerId, config.speed)
                    if (!stopped) play(audio)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Neural TTS failed", t)
                mainHandler.post { listener?.onError(t.message ?: "Neural TTS failed") }
            } finally {
                busy.set(false)
                if (!stopped) mainHandler.post { listener?.onSpeakingFinished() }
            }
        }
        return true
    }

    fun stop() {
        stopped = true
        track?.let { current ->
            runCatching { current.pause() }
            runCatching { current.flush() }
            runCatching { current.stop() }
        }
    }

    fun isSpeaking(): Boolean = busy.get()

    fun release() {
        released = true
        stop()
        executor.shutdownNow()
        synchronized(this) {
            engine?.release()
            engine = null
        }
    }

    @Synchronized
    private fun engine(): OfflineTts {
        engine?.let { return it }
        val paths = config.resolvePaths()
        val vits = OfflineTtsVitsModelConfig(
            model = paths.model.absolutePath,
            lexicon = paths.lexicon?.absolutePath ?: "",
            tokens = paths.tokens.absolutePath,
            dataDir = "",
            dictDir = "",
            noiseScale = 0.667f,
            noiseScaleW = 0.8f,
            lengthScale = 1.0f
        )
        val modelConfig = OfflineTtsModelConfig(
            vits = vits,
            matcha = OfflineTtsMatchaModelConfig(),
            kokoro = OfflineTtsKokoroModelConfig(),
            zipvoice = OfflineTtsZipVoiceModelConfig(),
            kitten = OfflineTtsKittenModelConfig(),
            pocket = OfflineTtsPocketModelConfig(),
            supertonic = OfflineTtsSupertonicModelConfig(),
            numThreads = config.numThreads,
            debug = false,
            provider = "cpu"
        )
        val ttsConfig = OfflineTtsConfig(
            model = modelConfig,
            ruleFsts = "",
            ruleFars = "",
            maxNumSentences = 1,
            silenceScale = 0.2f
        )
        return OfflineTts(config = ttsConfig).also { engine = it }
    }

    private fun play(audio: GeneratedAudio) {
        val samples = audio.samples
        if (samples.isEmpty()) return
        val sampleRate = audio.sampleRate
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        val player = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBuffer, samples.size * Float.SIZE_BYTES))
            .build()
        track = player
        var written = 0
        try {
            player.play()
            while (written < samples.size && !stopped) {
                val count = player.write(samples, written, samples.size - written, AudioTrack.WRITE_BLOCKING)
                if (count <= 0) break
                written += count
            }
        } catch (e: Exception) {
            Log.w(TAG, "Playback failed", e)
        } finally {
            track = null
            runCatching { player.stop() }
            player.release()
        }
    }

    companion object {
        private const val TAG = "NeuralSpeaker"
    }
}
