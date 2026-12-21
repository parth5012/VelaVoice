package com.velavoice.sdk.tts

/**
 * Configuration for [VelaSpeaker].
 *
 * [allowNetworkVoices] defaults to `false`: the speaker stays fully offline
 * unless the caller explicitly opts in to voices that require a network.
 */
data class TtsConfig(
    val speechRate: Float = 1.0f,
    val pitch: Float = 1.0f,
    val preferredVoiceName: String? = null,
    val allowNetworkVoices: Boolean = false,
    val maxChunkChars: Int = TextChunker.DEFAULT_MAX_CHARS
)
