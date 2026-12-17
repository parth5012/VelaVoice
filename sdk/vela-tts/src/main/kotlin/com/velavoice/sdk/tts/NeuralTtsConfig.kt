package com.velavoice.sdk.tts

import java.io.File

/**
 * Files that make up one neural TTS voice on disk.
 *
 * A voice directory contains exactly one `.onnx` model, a `tokens.txt`
 * frontend file, and optionally a shared lexicon file.
 */
data class NeuralTtsConfig(
    val modelDir: String,
    val modelFile: String = "model.onnx",
    val tokensFile: String = "tokens.txt",
    val lexiconFile: String? = null,
    val speakerId: Int = 0,
    val speed: Float = 1.0f,
    val numThreads: Int = 2
) {

    data class Paths(
        val model: File,
        val tokens: File,
        val lexicon: File?
    )

    /**
     * Resolves and validates every required file.
     * @throws IllegalArgumentException when the directory or a required file
     * is missing or empty.
     */
    fun resolvePaths(): Paths {
        val dir = File(modelDir)
        require(dir.isDirectory) { "Voice directory not found: $modelDir" }
        val model = File(dir, modelFile)
        require(model.isFile && model.length() > 0) { "Missing or empty model file: $modelFile" }
        val tokens = File(dir, tokensFile)
        require(tokens.isFile && tokens.length() > 0) { "Missing or empty tokens file: $tokensFile" }
        val lexicon = lexiconFile?.let { File(dir, it) }?.takeIf { it.isFile }
        return Paths(model, tokens, lexicon)
    }
}
