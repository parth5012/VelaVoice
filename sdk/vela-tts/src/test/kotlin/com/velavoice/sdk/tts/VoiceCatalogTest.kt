package com.velavoice.sdk.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceCatalogTest {

    private fun voice(
        name: String,
        locale: String,
        quality: Int = 300,
        requiresNetwork: Boolean = false
    ) = SpeakerVoice(
        name = name,
        locale = locale,
        displayName = "$locale ($name)",
        quality = quality,
        latency = 300,
        requiresNetwork = requiresNetwork
    )

    @Test
    fun `network voices are excluded by default`() {
        val voices = listOf(
            voice("offline-en", "en-US"),
            voice("cloud-en", "en-US", requiresNetwork = true)
        )
        assertEquals(listOf("offline-en"), VoiceCatalog.selectable(voices).map { it.name })
    }

    @Test
    fun `network voices are included when explicitly allowed`() {
        val voices = listOf(
            voice("offline-en", "en-US"),
            voice("cloud-en", "en-US", requiresNetwork = true)
        )
        assertEquals(
            setOf("offline-en", "cloud-en"),
            VoiceCatalog.selectable(voices, allowNetwork = true).map { it.name }.toSet()
        )
    }

    @Test
    fun `duplicate names are collapsed and higher quality sorts first`() {
        val voices = listOf(
            voice("a", "en-US", quality = 200),
            voice("a", "en-US", quality = 400),
            voice("b", "en-US", quality = 300)
        )
        val selected = VoiceCatalog.selectable(voices)
        assertEquals(listOf("a", "b"), selected.map { it.name })
        assertEquals(400, selected.first().quality)
    }

    @Test
    fun `default voice prefers exact locale then language then first`() {
        val voices = listOf(
            voice("de", "de-DE"),
            voice("en-gb", "en-GB"),
            voice("en-us", "en-US")
        )
        assertEquals("en-us", VoiceCatalog.defaultVoice(voices, "en-US")?.name)
        assertEquals("en-gb", VoiceCatalog.defaultVoice(voices, "en-CA")?.name)
        assertEquals("de", VoiceCatalog.defaultVoice(voices, "fr-FR")?.name)
    }

    @Test
    fun `default voice is null when nothing is available`() {
        assertNull(VoiceCatalog.defaultVoice(emptyList(), "en-US"))
        assertNull(
            VoiceCatalog.defaultVoice(
                listOf(voice("cloud", "en-US", requiresNetwork = true)),
                "en-US"
            )
        )
    }
}
