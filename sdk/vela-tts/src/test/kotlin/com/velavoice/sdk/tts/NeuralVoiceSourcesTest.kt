package com.velavoice.sdk.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NeuralVoiceSourcesTest {

    @Test
    fun `catalog entries are well formed`() {
        assertTrue(NeuralVoiceSources.ALL.isNotEmpty())
        val ids = NeuralVoiceSources.ALL.map { it.id }
        assertEquals("voice ids must be unique", ids.size, ids.toSet().size)
        NeuralVoiceSources.ALL.forEach { source ->
            assertTrue(VoiceDownloader.isSafeComponent(source.id))
            assertTrue(source.displayName.isNotBlank())
            assertTrue(source.language.isNotBlank())
            assertTrue(source.files.isNotEmpty())
            source.files.forEach { file ->
                assertTrue("unsafe file name ${file.name}", VoiceDownloader.isSafeComponent(file.name))
                assertTrue("${file.name} must be https", file.url.startsWith("https://"))
                assertTrue("${file.name} needs a pinned hash", Regex("^[0-9a-f]{64}$").matches(file.sha256))
                assertTrue("${file.name} needs a size", file.sizeBytes > 0)
            }
            assertTrue(source.files.any { it.name.endsWith(".onnx") })
            assertTrue(source.files.any { it.name == NeuralVoiceCatalog.TOKENS_FILE })
        }
    }

    @Test
    fun `find resolves known ids only`() {
        val first = NeuralVoiceSources.ALL.first()
        assertNotNull(NeuralVoiceSources.find(first.id))
        assertNull(NeuralVoiceSources.find("nope"))
    }
}
