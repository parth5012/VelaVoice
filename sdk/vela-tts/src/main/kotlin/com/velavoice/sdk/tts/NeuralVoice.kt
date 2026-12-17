package com.velavoice.sdk.tts

/**
 * One neural voice discovered on disk. [modelDir] is an app-private directory;
 * the model files are never loaded from world-readable storage.
 */
data class NeuralVoice(
    val id: String,
    val displayName: String,
    val modelDir: String,
    val modelFile: String,
    val tokensFile: String,
    val lexiconFile: String? = null
) {
    fun toConfig(
        speakerId: Int = 0,
        speed: Float = 1.0f,
        numThreads: Int = 2
    ): NeuralTtsConfig = NeuralTtsConfig(
        modelDir = modelDir,
        modelFile = modelFile,
        tokensFile = tokensFile,
        lexiconFile = lexiconFile,
        speakerId = speakerId,
        speed = speed,
        numThreads = numThreads
    )
}
