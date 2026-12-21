package com.velavoice.sdk.tts

import java.io.File

/**
 * Discovers neural voices installed under a root directory.
 *
 * A valid voice directory has at least one non-empty `.onnx` model and a
 * non-empty `tokens.txt`. Anything else is ignored instead of failing the
 * whole scan, so one broken download cannot hide the other voices.
 */
object NeuralVoiceCatalog {

    const val TOKENS_FILE = "tokens.txt"
    const val LEXICON_FILE = "lexicon.txt"

    fun discover(root: File): List<NeuralVoice> {
        if (!root.isDirectory) return emptyList()
        return root.listFiles().orEmpty()
            .filter { it.isDirectory }
            .mapNotNull { dir -> voiceOf(dir) }
            .sortedBy { it.displayName.lowercase() }
    }

    private fun voiceOf(dir: File): NeuralVoice? {
        val model = dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) && it.length() > 0 }
            .minByOrNull { it.name }
            ?: return null
        val tokens = File(dir, TOKENS_FILE)
        if (!tokens.isFile || tokens.length() == 0L) return null
        val lexicon = File(dir, LEXICON_FILE).takeIf { it.isFile && it.length() > 0 }
        return NeuralVoice(
            id = dir.name,
            displayName = dir.name.replace('_', ' ').replace('-', ' '),
            modelDir = dir.absolutePath,
            modelFile = model.name,
            tokensFile = TOKENS_FILE,
            lexiconFile = lexicon?.name
        )
    }
}
