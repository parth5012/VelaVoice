package com.velavoice.sdk.tts

/**
 * Built-in catalog of downloadable neural voices.
 *
 * Every file is pinned by SHA-256. Sources are the official sherpa-onnx
 * re-packaged Piper voices on HuggingFace plus the shared English lexicon from
 * the sherpa-onnx release assets. All downloads are HTTPS and stay on-device
 * after installation.
 */
object NeuralVoiceSources {

    private const val HF = "https://huggingface.co/csukuangfj"
    private const val LEXICON_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/lexicon-en-us.txt"
    private const val LEXICON_SHA256 =
        "8b67ae549a465eee78f92ecb74644ad90c3c58ce65f19c68baf85878a10ef73a"
    private const val LEXICON_BYTES = 6_305_773L

    private const val TOKENS_SHA256 =
        "87c8ef66eae5473ed0cc0366b3964c736ca6c5f676c979522ea31234e47430b9"
    private const val TOKENS_BYTES = 921L

    val ALL: List<NeuralVoiceSource> = listOf(
        NeuralVoiceSource(
            id = "en_US-lessac-medium",
            displayName = "Lessac (English US)",
            language = "en-US",
            files = listOf(
                VoiceFile(
                    name = "en_US-lessac-medium.onnx",
                    url = "$HF/vits-piper-en_US-lessac-medium/resolve/main/en_US-lessac-medium.onnx",
                    sha256 = "ea793a648ce0370665f99fbf891eae3b3a973565c72b08534bb5b2c04e8f2332",
                    sizeBytes = 63_201_425L
                ),
                VoiceFile(
                    name = "tokens.txt",
                    url = "$HF/vits-piper-en_US-lessac-medium/resolve/main/tokens.txt",
                    sha256 = TOKENS_SHA256,
                    sizeBytes = TOKENS_BYTES
                ),
                VoiceFile(
                    name = "lexicon.txt",
                    url = LEXICON_URL,
                    sha256 = LEXICON_SHA256,
                    sizeBytes = LEXICON_BYTES
                )
            )
        ),
        NeuralVoiceSource(
            id = "en_US-amy-medium",
            displayName = "Amy (English US)",
            language = "en-US",
            files = listOf(
                VoiceFile(
                    name = "en_US-amy-medium.onnx",
                    url = "$HF/vits-piper-en_US-amy-medium/resolve/main/en_US-amy-medium.onnx",
                    sha256 = "fbaa8e36d8f26fe6f3ebb65cab461e629d8b37a5b7c5fb78fb64317db73e1c25",
                    sizeBytes = 63_201_425L
                ),
                VoiceFile(
                    name = "tokens.txt",
                    url = "$HF/vits-piper-en_US-amy-medium/resolve/main/tokens.txt",
                    sha256 = TOKENS_SHA256,
                    sizeBytes = TOKENS_BYTES
                ),
                VoiceFile(
                    name = "lexicon.txt",
                    url = LEXICON_URL,
                    sha256 = LEXICON_SHA256,
                    sizeBytes = LEXICON_BYTES
                )
            )
        )
    )

    fun find(id: String): NeuralVoiceSource? = ALL.firstOrNull { it.id == id }
}
