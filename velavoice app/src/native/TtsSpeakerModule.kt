package com.velavoice.app

import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.velavoice.sdk.tts.VelaSpeaker

/**
 * React Native bridge for the on-device [VelaSpeaker] (SDK `vela-tts`).
 *
 * All voices are local/offline by default; the speaker never enables a voice
 * that requires a network connection. Init is asynchronous, so every method
 * that needs the engine waits through [VelaSpeaker.withReady].
 */
class TtsSpeakerModule(reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    private val speaker = VelaSpeaker(reactContext)

    override fun getName(): String = "TtsSpeaker"

    @ReactMethod
    fun getVoices(promise: Promise) {
        speaker.withReady { ready ->
            if (!ready) {
                promise.reject("TTS_UNAVAILABLE", "No on-device text-to-speech engine is available")
                return@withReady
            }
            val voices = Arguments.createArray()
            speaker.availableVoices().forEach { voice ->
                voices.pushMap(Arguments.createMap().apply {
                    putString("name", voice.name)
                    putString("locale", voice.locale)
                    putString("displayName", voice.displayName)
                    putInt("quality", voice.quality)
                    putInt("latency", voice.latency)
                })
            }
            promise.resolve(voices)
        }
    }

    @ReactMethod
    fun setVoice(name: String, promise: Promise) {
        speaker.withReady { ready ->
            promise.resolve(ready && speaker.setVoice(name))
        }
    }

    @ReactMethod
    fun speak(text: String, promise: Promise) {
        speaker.withReady { ready ->
            promise.resolve(ready && speaker.speak(text))
        }
    }

    @ReactMethod
    fun stop(promise: Promise) {
        speaker.stop()
        promise.resolve(true)
    }

    @ReactMethod
    fun isSpeaking(promise: Promise) {
        promise.resolve(speaker.isSpeaking())
    }

    @ReactMethod
    fun setRate(rate: Double) {
        speaker.setSpeechRate(rate.toFloat())
    }

    @ReactMethod
    fun setPitch(pitch: Double) {
        speaker.setPitch(pitch.toFloat())
    }

    override fun invalidate() {
        speaker.release()
        super.invalidate()
    }
}
