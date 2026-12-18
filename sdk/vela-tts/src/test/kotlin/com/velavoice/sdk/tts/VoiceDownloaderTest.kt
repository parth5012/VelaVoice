package com.velavoice.sdk.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

class VoiceDownloaderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val modelBytes = "fake-onnx-model-bytes".toByteArray()
    private val tokensBytes = "a 1\nb 2\n".toByteArray()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun source(
        id: String = "voice-en",
        modelSizeCap: Long = modelBytes.size.toLong()
    ): NeuralVoiceSource = NeuralVoiceSource(
        id = id,
        displayName = "Test Voice",
        language = "en",
        files = listOf(
            VoiceFile("model.onnx", "https://example.test/model.onnx", sha256(modelBytes), modelSizeCap),
            VoiceFile("tokens.txt", "https://example.test/tokens.txt", sha256(tokensBytes), tokensBytes.size.toLong())
        )
    )

    private fun fetch(
        model: ByteArray = modelBytes,
        tokens: ByteArray = tokensBytes
    ): (VoiceFile) -> ByteArrayInputStream = { file ->
        ByteArrayInputStream(if (file.name == "model.onnx") model else tokens)
    }

    @Test
    fun `install verifies files, reports progress and discovers the voice`() {
        val progress = mutableListOf<VoiceInstallProgress>()
        val result = VoiceDownloader(temp.root, fetch()).install(source()) { progress.add(it) }

        assertTrue(result is VoiceInstallResult.Installed)
        val installed = (result as VoiceInstallResult.Installed).voice
        assertEquals("voice-en", installed.id)
        assertTrue(File(temp.root, "voice-en/model.onnx").isFile)
        assertTrue(File(temp.root, "voice-en/tokens.txt").isFile)
        assertFalse(File(temp.root, "voice-en.tmp").exists())
        assertTrue(progress.isNotEmpty())
        assertEquals(1f, progress.last().fraction, 0.0001f)
        assertTrue(progress.last().downloadedBytes == source().totalBytes)
    }

    @Test
    fun `second install is a no-op returning the existing voice`() {
        val downloader = VoiceDownloader(temp.root, fetch())
        assertTrue(downloader.install(source()) is VoiceInstallResult.Installed)
        var fetchedAgain = false
        val second = VoiceDownloader(temp.root) { file ->
            fetchedAgain = true
            ByteArrayInputStream(if (file.name == "model.onnx") modelBytes else tokensBytes)
        }.install(source())
        assertTrue(second is VoiceInstallResult.Installed)
        assertFalse("already-installed voice must not re-download", fetchedAgain)
    }

    @Test
    fun `checksum mismatch fails and leaves nothing behind`() {
        val downloader = VoiceDownloader(temp.root, fetch(model = "tampered".toByteArray()))
        val result = downloader.install(source())

        assertTrue(result is VoiceInstallResult.Failed)
        assertTrue((result as VoiceInstallResult.Failed).reason.contains("Checksum mismatch"))
        assertFalse(File(temp.root, "voice-en").exists())
        assertFalse(File(temp.root, "voice-en.tmp").exists())
        assertFalse(downloader.isInstalled(source()))
    }

    @Test
    fun `size cap stops an oversized download`() {
        val downloader = VoiceDownloader(temp.root, fetch())
        val result = downloader.install(source(modelSizeCap = 4))

        assertTrue(result is VoiceInstallResult.Failed)
        assertTrue((result as VoiceInstallResult.Failed).reason.contains("Size cap"))
        assertFalse(File(temp.root, "voice-en.tmp").exists())
    }

    @Test
    fun `cancel stops the download and cleans staging`() {
        val holder = arrayOfNulls<VoiceDownloader>(1)
        val downloader = VoiceDownloader(temp.root) { file ->
            holder[0]!!.cancel()
            ByteArrayInputStream(if (file.name == "model.onnx") modelBytes else tokensBytes)
        }
        holder[0] = downloader

        val result = downloader.install(source())

        assertTrue(result is VoiceInstallResult.Cancelled)
        assertFalse(File(temp.root, "voice-en").exists())
        assertFalse(File(temp.root, "voice-en.tmp").exists())
    }

    @Test
    fun `unsafe ids and file names are refused`() {
        val downloader = VoiceDownloader(temp.root, fetch())
        assertTrue(downloader.install(source(id = "../escape")) is VoiceInstallResult.Failed)
        assertFalse(File(temp.root.parentFile, "escape").exists())
        assertFalse(downloader.delete("../escape"))

        val unsafe = source().copy(
            files = listOf(
                VoiceFile("../model.onnx", "https://example.test/m", sha256(modelBytes), modelBytes.size.toLong())
            )
        )
        assertTrue(downloader.install(unsafe) is VoiceInstallResult.Failed)
    }

    @Test
    fun `delete removes an installed voice only`() {
        val downloader = VoiceDownloader(temp.root, fetch())
        downloader.install(source())
        assertTrue(File(temp.root, "voice-en").isDirectory)
        assertTrue(downloader.delete("voice-en"))
        assertFalse(File(temp.root, "voice-en").exists())
    }

    @Test
    fun `safe component rejects traversal and separators`() {
        assertTrue(VoiceDownloader.isSafeComponent("en_US-lessac-medium"))
        assertFalse(VoiceDownloader.isSafeComponent(".."))
        assertFalse(VoiceDownloader.isSafeComponent("a/b"))
        assertFalse(VoiceDownloader.isSafeComponent("a\\b"))
        assertFalse(VoiceDownloader.isSafeComponent("a..b"))
        assertFalse(VoiceDownloader.isSafeComponent(""))
        assertFalse(VoiceDownloader.isSafeComponent(".hidden"))
    }
}
