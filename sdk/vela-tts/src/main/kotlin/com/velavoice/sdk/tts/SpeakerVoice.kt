package com.velavoice.sdk.tts

/**
 * A TTS voice as exposed to callers, decoupled from the platform
 * [android.speech.tts.Voice] type so it can be tested on a plain JVM.
 */
data class SpeakerVoice(
    val name: String,
    val locale: String,
    val displayName: String,
    val quality: Int,
    val latency: Int,
    val requiresNetwork: Boolean
)
