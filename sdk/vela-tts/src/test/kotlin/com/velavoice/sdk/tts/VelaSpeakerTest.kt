package com.velavoice.sdk.tts

import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowTextToSpeech
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class VelaSpeakerTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ShadowTextToSpeech.reset()
    }

    /**
     * Builds a speaker and drives the platform init callback the way the real
     * TextToSpeech connection would (Robolectric's shadow never calls onInit).
     */
    private fun readySpeaker(config: TtsConfig = TtsConfig()): VelaSpeaker {
        val speaker = VelaSpeaker(app, config)
        var ready: Boolean? = null
        speaker.withReady { ready = it }
        val tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowOf(tts).onInitListener.onInit(TextToSpeech.SUCCESS)
        assertEquals(true, ready)
        return speaker
    }

    private fun shadowOfLast() = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())

    @Test
    fun `becomes ready and hides network voices by default`() {
        ShadowTextToSpeech.addVoice(Voice("offline-en", Locale.US, 400, 300, false, emptySet()))
        ShadowTextToSpeech.addVoice(Voice("cloud-en", Locale.US, 400, 300, true, emptySet()))
        val speaker = readySpeaker()
        assertEquals(listOf("offline-en"), speaker.availableVoices().map { it.name })
        speaker.release()
    }

    @Test
    fun `setVoice accepts offline voices and refuses network voices`() {
        ShadowTextToSpeech.addVoice(Voice("offline-en", Locale.US, 400, 300, false, emptySet()))
        ShadowTextToSpeech.addVoice(Voice("cloud-en", Locale.US, 400, 300, true, emptySet()))
        val speaker = readySpeaker()
        assertTrue(speaker.setVoice("offline-en"))
        assertEquals("offline-en", speaker.currentVoiceName())
        assertFalse(speaker.setVoice("cloud-en"))
        assertFalse(speaker.setVoice("does-not-exist"))
        speaker.release()
    }

    @Test
    fun `speak queues first utterance with flush then add`() {
        val speaker = readySpeaker()
        assertTrue(speaker.speak("Hello there."))
        val shadow = shadowOfLast()
        assertEquals(listOf("Hello there."), shadow.spokenTextList)
        assertEquals(TextToSpeech.QUEUE_FLUSH, shadow.queueMode)

        assertTrue(speaker.speak("Second utterance."))
        assertEquals(TextToSpeech.QUEUE_ADD, shadow.queueMode)
        assertTrue(shadow.spokenTextList.contains("Second utterance."))
        speaker.release()
    }

    @Test
    fun `long text is split into several utterances`() {
        val text = (1..20).joinToString("\n") { "Line $it." }
        val speaker = readySpeaker(TtsConfig(maxChunkChars = 40))
        assertTrue(speaker.speak(text))
        val shadow = shadowOfLast()
        assertTrue("expected multiple chunks", shadow.spokenTextList.size > 1)
        shadow.spokenTextList.forEach { assertTrue(it.length <= 40) }
        speaker.release()
    }

    @Test
    fun `finished callback fires after the last utterance completes`() {
        val speaker = readySpeaker()
        var finished = 0
        speaker.listener = object : SpeakerListener {
            override fun onSpeakingFinished() {
                finished++
            }
        }
        assertTrue(speaker.speak("One utterance."))
        shadowOfLast().utteranceProgressListener.onDone("any-id")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, finished)
        speaker.release()
    }

    @Test
    fun `stop clears the queue and release shuts the engine down`() {
        val speaker = readySpeaker()
        assertTrue(speaker.speak("Hello."))
        speaker.stop()
        assertFalse(speaker.isSpeaking())
        val shadow = shadowOfLast()
        assertTrue(shadow.isStopped)
        speaker.release()
        assertTrue(shadow.isShutdown)
    }
}
