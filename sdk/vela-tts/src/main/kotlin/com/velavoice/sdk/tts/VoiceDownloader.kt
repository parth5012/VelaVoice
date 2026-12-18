package com.velavoice.sdk.tts

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Progress of one voice installation, reported per read chunk. */
data class VoiceInstallProgress(
    val voiceId: String,
    val file: String,
    val fileIndex: Int,
    val fileCount: Int,
    val downloadedBytes: Long,
    val totalBytes: Long
) {
    val fraction: Float
        get() = if (totalBytes <= 0L) 0f else (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
}

sealed interface VoiceInstallResult {
    data class Installed(val voice: NeuralVoice) : VoiceInstallResult
    data class Failed(val reason: String) : VoiceInstallResult
    data object Cancelled : VoiceInstallResult
}

/**
 * Downloads and installs neural voices into an app-private directory.
 *
 * Every file is verified against its pinned SHA-256 before the voice becomes
 * visible to [NeuralVoiceCatalog] (staged in `<id>.tmp`, renamed on success).
 * The HTTP fetch is injectable so the whole flow is testable on the JVM.
 */
class VoiceDownloader(
    private val rootDir: File,
    private val fetch: (VoiceFile) -> InputStream = ::openHttp
) {

    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
    }

    fun installedVoices(): List<NeuralVoice> = NeuralVoiceCatalog.discover(rootDir)

    fun isInstalled(source: NeuralVoiceSource): Boolean {
        if (!isSafeComponent(source.id)) return false
        val dir = File(rootDir, source.id)
        if (!dir.isDirectory) return false
        return source.files.all { file ->
            val installed = File(dir, file.name)
            installed.isFile && installed.length() > 0
        }
    }

    /** Deletes an installed voice. Refuses path-traversal ids. */
    fun delete(id: String): Boolean {
        if (!isSafeComponent(id)) return false
        return File(rootDir, id).deleteRecursively()
    }

    fun install(
        source: NeuralVoiceSource,
        onProgress: (VoiceInstallProgress) -> Unit = {}
    ): VoiceInstallResult {
        if (!isSafeComponent(source.id)) return VoiceInstallResult.Failed("Unsafe voice id")
        if (source.files.isEmpty()) return VoiceInstallResult.Failed("Voice has no files")
        if (source.files.any { !isSafeComponent(it.name) }) {
            return VoiceInstallResult.Failed("Unsafe file name in voice bundle")
        }
        val target = File(rootDir, source.id)
        if (isInstalled(source)) {
            val existing = installedVoices().firstOrNull { it.id == source.id }
                ?: return VoiceInstallResult.Failed("Installed voice is incomplete")
            return VoiceInstallResult.Installed(existing)
        }

        val staging = File(rootDir, "${source.id}.tmp")
        staging.deleteRecursively()
        if (!staging.mkdirs()) return VoiceInstallResult.Failed("Cannot create staging directory")

        val total = source.totalBytes
        var completedBytes = 0L
        try {
            for ((index, file) in source.files.withIndex()) {
                if (cancelled) {
                    staging.deleteRecursively()
                    return VoiceInstallResult.Cancelled
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var fileBytes = 0L
                var failure: String? = null
                FileOutputStream(File(staging, file.name)).use { out ->
                    fetch(file).use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (failure == null && !cancelled) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            fileBytes += read
                            if (fileBytes > file.sizeBytes) {
                                failure = "Size cap exceeded for ${file.name}"
                                break
                            }
                            onProgress(
                                VoiceInstallProgress(
                                    voiceId = source.id,
                                    file = file.name,
                                    fileIndex = index,
                                    fileCount = source.files.size,
                                    downloadedBytes = completedBytes + fileBytes,
                                    totalBytes = total
                                )
                            )
                        }
                    }
                }
                if (cancelled) {
                    staging.deleteRecursively()
                    return VoiceInstallResult.Cancelled
                }
                failure?.let {
                    staging.deleteRecursively()
                    return VoiceInstallResult.Failed(it)
                }
                val actual = digest.digest().toHex()
                if (!actual.equals(file.sha256, ignoreCase = true)) {
                    staging.deleteRecursively()
                    return VoiceInstallResult.Failed("Checksum mismatch for ${file.name}")
                }
                completedBytes += fileBytes
            }

            if (target.exists()) target.deleteRecursively()
            if (!staging.renameTo(target)) {
                staging.deleteRecursively()
                return VoiceInstallResult.Failed("Could not move voice into place")
            }
            val voice = installedVoices().firstOrNull { it.id == source.id }
                ?: return VoiceInstallResult.Failed("Installed files are not a valid voice")
            return VoiceInstallResult.Installed(voice)
        } catch (e: Exception) {
            staging.deleteRecursively()
            return VoiceInstallResult.Failed(e.message ?: "Download failed")
        }
    }

    companion object {
        private const val BUFFER_SIZE = 64 * 1024

        /** Single path component: no separators, no traversal, no hidden dot names. */
        internal fun isSafeComponent(name: String): Boolean {
            if (name.isBlank() || name == "." || name == "..") return false
            if (name.startsWith(".")) return false
            if (name.startsWith("/") || name.startsWith("\\")) return false
            if (name.contains('/') || name.contains('\\')) return false
            if (name.contains("..")) return false
            return true
        }

        private fun ByteArray.toHex(): String =
            joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}

private fun openHttp(file: VoiceFile): InputStream {
    val connection = URL(file.url).openConnection() as HttpURLConnection
    connection.connectTimeout = 15_000
    connection.readTimeout = 30_000
    connection.instanceFollowRedirects = true
    connection.setRequestProperty("User-Agent", "VelaVoice/1.0 (Android)")
    val code = connection.responseCode
    if (code !in 200..299) {
        connection.disconnect()
        throw IllegalStateException("HTTP $code for ${file.name}")
    }
    return connection.inputStream
}
