package com.velavoice.sdk.tts

/**
 * Splits long text into TTS-safe chunks.
 *
 * Android's TextToSpeech rejects (or silently truncates) very long input, so
 * every utterance is capped at [DEFAULT_MAX_CHARS]. Chunks keep the source line
 * structure: a line break stays a line break, and blank lines start a new
 * chunk. An oversized single line is split at the last sentence/word boundary
 * that fits, falling back to a hard cut for unbroken tokens (URLs, base64).
 */
object TextChunker {

    /** Conservative cap: the platform limit is ~4000 chars per utterance. */
    const val DEFAULT_MAX_CHARS = 3000

    fun chunk(text: String, maxChars: Int = DEFAULT_MAX_CHARS): List<String> {
        require(maxChars > 0) { "maxChars must be positive" }
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isBlank()) return emptyList()

        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        fun flush() {
            val value = current.toString().trim()
            if (value.isNotEmpty()) chunks.add(value)
            current.setLength(0)
        }

        fun append(unit: String) {
            for (piece in splitOversized(unit, maxChars)) {
                val needed = if (current.isEmpty()) piece.length else piece.length + 1
                if (current.length + needed > maxChars) flush()
                if (current.isNotEmpty()) current.append('\n')
                current.append(piece)
            }
        }

        for (line in normalized.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                flush()
            } else {
                append(trimmed)
            }
        }
        flush()
        return chunks
    }

    private fun splitOversized(unit: String, maxChars: Int): List<String> {
        if (unit.length <= maxChars) return listOf(unit)
        val pieces = mutableListOf<String>()
        var rest = unit
        while (rest.length > maxChars) {
            val window = rest.substring(0, maxChars)
            var cut = window.lastIndexOfAny(charArrayOf(' ', '\t', '.', '!', '?', ';', ',', ':', '、', '。'))
            // Only accept a boundary in the back half; else hard-cut.
            cut = if (cut > maxChars / 2) cut + 1 else maxChars
            pieces.add(rest.substring(0, cut).trim())
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) pieces.add(rest)
        return pieces.filter { it.isNotEmpty() }
    }
}
