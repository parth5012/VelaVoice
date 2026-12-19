// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.tts

import android.content.Context
import com.velavoice.sdk.tts.NeuralSpeaker
import com.velavoice.sdk.tts.NeuralVoice
import com.velavoice.sdk.tts.NeuralVoiceCatalog
import com.velavoice.sdk.tts.SpeakerListener
import com.velavoice.sdk.tts.SpeakerVoice
import com.velavoice.sdk.tts.VelaSpeaker
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import java.io.File

/**
 * Single owner of text-to-speech for VelaBoard.
 *
 * Routes between the platform TTS engine ([VelaSpeaker], offline voices only)
 * and on-device neural voices ([NeuralSpeaker], sherpa-onnx) based on the voice
 * selected in settings. Neural voices live under `filesDir/tts_voices/<id>` and
 * are installed by [com.velavoice.sdk.tts.VoiceDownloader].
 */
object VelaTtsManager {

    const val VOICES_DIR = "tts_voices"

    private var speaker: VelaSpeaker? = null
    private var neural: NeuralSpeaker? = null
    private var neuralKey: String? = null

    /** Queue-drained / error callbacks, forwarded to whichever engine speaks. */
    @Volatile
    var listener: SpeakerListener? = null
        set(value) {
            field = value
            speaker?.listener = value
            neural?.listener = value
        }

    @Synchronized
    fun init(context: Context) {
        if (speaker == null) speaker = VelaSpeaker(context.applicationContext)
    }

    fun voicesDir(context: Context): File =
        File(context.filesDir, VOICES_DIR).apply { mkdirs() }

    fun installedNeuralVoices(context: Context): List<NeuralVoice> =
        NeuralVoiceCatalog.discover(voicesDir(context))

    fun systemVoices(context: Context, onReady: (List<SpeakerVoice>) -> Unit) {
        init(context)
        speaker?.withReady { ready ->
            onReady(if (ready) speaker?.availableVoices().orEmpty() else emptyList())
        }
    }

    fun selectedVoice(context: Context): String =
        context.prefs().getString(Settings.PREF_VELA_TTS_VOICE, Defaults.PREF_VELA_TTS_VOICE).orEmpty()

    fun setSelectedVoice(context: Context, id: String) {
        context.prefs().edit().putString(Settings.PREF_VELA_TTS_VOICE, id).apply()
    }

    fun rate(context: Context): Float =
        context.prefs().getInt(Settings.PREF_VELA_TTS_RATE, Defaults.PREF_VELA_TTS_RATE) / 100f

    fun pitch(context: Context): Float =
        context.prefs().getInt(Settings.PREF_VELA_TTS_PITCH, Defaults.PREF_VELA_TTS_PITCH) / 100f

    fun setRate(context: Context, percent: Int) {
        context.prefs().edit().putInt(Settings.PREF_VELA_TTS_RATE, percent.coerceIn(50, 200)).apply()
    }

    fun setPitch(context: Context, percent: Int) {
        context.prefs().edit().putInt(Settings.PREF_VELA_TTS_PITCH, percent.coerceIn(50, 200)).apply()
    }

    fun isNeuralSelected(context: Context): Boolean =
        installedNeuralVoices(context).any { it.id == selectedVoice(context) }

    @Synchronized
    fun speak(context: Context, text: String): Boolean {
        init(context)
        if (text.isBlank()) return false
        val selected = selectedVoice(context)
        val neuralVoice = installedNeuralVoices(context).firstOrNull { it.id == selected }
        return if (neuralVoice != null) {
            speakNeural(context, neuralVoice, text)
        } else {
            speakPlatform(context, text)
        }
    }

    private fun speakPlatform(context: Context, text: String): Boolean {
        val engine = speaker ?: return false
        engine.setSpeechRate(rate(context))
        engine.setPitch(pitch(context))
        engine.listener = listener
        return engine.speak(text)
    }

    private fun speakNeural(context: Context, voice: NeuralVoice, text: String): Boolean {
        val speed = rate(context)
        val key = "${voice.id}:$speed"
        if (neural == null || neuralKey != key) {
            neural?.release()
            neural = NeuralSpeaker(voice.toConfig(speed = speed)).also { it.listener = listener }
            neuralKey = key
        }
        return neural?.speak(text) == true
    }

    fun stop() {
        speaker?.stop()
        neural?.stop()
    }

    fun isSpeaking(): Boolean = speaker?.isSpeaking() == true || neural?.isSpeaking() == true

    @Synchronized
    fun release() {
        speaker?.release()
        speaker = null
        neural?.release()
        neural = null
        neuralKey = null
    }
}
