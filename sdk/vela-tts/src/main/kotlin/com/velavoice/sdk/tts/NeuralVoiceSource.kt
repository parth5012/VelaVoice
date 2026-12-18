package com.velavoice.sdk.tts

/**
 * One downloadable file of a neural voice.
 *
 * [sha256] is mandatory: a voice bundle is only installed when every file
 * matches its pinned hash. [sizeBytes] is a sanity cap for the HTTP read, not
 * a trust anchor (the hash is).
 */
data class VoiceFile(
    val name: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long
)

/** A neural voice that can be installed at runtime. */
data class NeuralVoiceSource(
    val id: String,
    val displayName: String,
    val language: String,
    val files: List<VoiceFile>
) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
}
