package com.velavoice.sdk.tts

/**
 * Pure voice-selection policy.
 *
 * Privacy-first: voices that need a network connection are excluded unless the
 * caller explicitly opts in ([com.velavoice.sdk.tts.TtsConfig.allowNetworkVoices]).
 */
object VoiceCatalog {

    fun selectable(voices: Iterable<SpeakerVoice>, allowNetwork: Boolean = false): List<SpeakerVoice> =
        voices
            .filter { allowNetwork || !it.requiresNetwork }
            .groupByNameKeepingBest()
            .sortedWith(
                compareBy<SpeakerVoice>(
                    { it.locale },
                    { -it.quality },
                    { it.name }
                )
            )

    /** A voice name can be reported twice (engine + system); keep the best copy. */
    private fun Iterable<SpeakerVoice>.groupByNameKeepingBest(): List<SpeakerVoice> {
        val best = LinkedHashMap<String, SpeakerVoice>()
        for (voice in this) {
            val existing = best[voice.name]
            if (existing == null || voice.quality > existing.quality) {
                best[voice.name] = voice
            }
        }
        return best.values.toList()
    }

    /**
     * Best voice for [preferredLocale] (BCP-47): exact tag first, then the same
     * language, then the first available offline voice.
     */
    fun defaultVoice(voices: Iterable<SpeakerVoice>, preferredLocale: String?): SpeakerVoice? {
        val available = selectable(voices)
        if (available.isEmpty()) return null
        if (!preferredLocale.isNullOrBlank()) {
            available.firstOrNull { it.locale.equals(preferredLocale, ignoreCase = true) }?.let { return it }
            val language = preferredLocale.substringBefore('-')
            available.firstOrNull {
                it.locale.substringBefore('-').equals(language, ignoreCase = true)
            }?.let { return it }
        }
        return available.first()
    }
}
