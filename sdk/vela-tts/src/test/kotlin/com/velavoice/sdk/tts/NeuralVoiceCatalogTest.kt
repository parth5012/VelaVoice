package com.velavoice.sdk.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NeuralVoiceCatalogTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun voiceDir(name: String, onnx: String = "model.onnx", tokens: Boolean = true): File {
        val dir = temp.newFolder(name)
        if (onnx.isNotEmpty()) File(dir, onnx).writeBytes(byteArrayOf(1, 2, 3))
        if (tokens) File(dir, NeuralVoiceCatalog.TOKENS_FILE).writeText("a 1\nb 2\n")
        return dir
    }

    @Test
    fun `discovers valid voices and ignores broken ones`() {
        voiceDir("en_US-lessac-medium")
        voiceDir("de_DE-thorsten-low", onnx = "voice.onnx")
        voiceDir("missing-model", onnx = "")
        voiceDir("missing-tokens", tokens = false)
        File(temp.root, "not-a-dir.txt").writeText("x")

        val voices = NeuralVoiceCatalog.discover(temp.root)

        assertEquals(listOf("de DE thorsten low", "en US lessac medium"), voices.map { it.displayName })
        assertEquals("de_DE-thorsten-low", voices[0].id)
        assertEquals("voice.onnx", voices[0].modelFile)
    }

    @Test
    fun `empty model file is ignored`() {
        val dir = temp.newFolder("empty-model")
        File(dir, "model.onnx").writeBytes(ByteArray(0))
        File(dir, NeuralVoiceCatalog.TOKENS_FILE).writeText("a 1\n")
        assertTrue(NeuralVoiceCatalog.discover(temp.root).isEmpty())
    }

    @Test
    fun `missing root returns empty list`() {
        assertTrue(NeuralVoiceCatalog.discover(File(temp.root, "nope")).isEmpty())
    }

    @Test
    fun `voice maps to a config and resolves its files`() {
        val dir = voiceDir("en_US-amy-medium")
        File(dir, NeuralVoiceCatalog.LEXICON_FILE).writeText("bonjour b ɔ̃ ʒ u ʁ\n")

        val voice = NeuralVoiceCatalog.discover(temp.root).single()
        val paths = voice.toConfig(speakerId = 1, speed = 0.9f).resolvePaths()

        assertEquals(File(dir, "model.onnx").absolutePath, paths.model.absolutePath)
        assertEquals(File(dir, "tokens.txt").absolutePath, paths.tokens.absolutePath)
        assertEquals(File(dir, "lexicon.txt").absolutePath, paths.lexicon?.absolutePath)
    }

    @Test
    fun `missing lexicon is tolerated but missing model throws`() {
        val dir = voiceDir("voice")
        val voice = NeuralVoiceCatalog.discover(temp.root).single()
        assertNull(voice.toConfig().resolvePaths().lexicon)

        File(dir, "model.onnx").delete()
        val failure = runCatching { voice.toConfig().resolvePaths() }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }
}
