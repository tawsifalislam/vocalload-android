package com.vocalload.app

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class SeparationModel(
    val vocals: File,
    val accompaniment: File,
)

class ModelCache(context: Context) {
    private val directory = context.filesDir
    private val vocals = File(directory, VOCALS_FILE)
    private val accompaniment = File(directory, ACCOMPANIMENT_FILE)
    private val artifacts = listOf(
        ModelArtifact(
            vocals,
            VOCALS_URL,
            VOCALS_SIZE,
            VOCALS_SHA256,
        ),
        ModelArtifact(
            accompaniment,
            ACCOMPANIMENT_URL,
            ACCOMPANIMENT_SIZE,
            ACCOMPANIMENT_SHA256,
        ),
    )

    fun isCached(): Boolean = artifacts.all(::isValid)

    fun ensureAvailable(onProgress: (Float) -> Unit): SeparationModel {
        removeLegacyUvrCache()
        val validArtifacts = artifacts.filter(::isValid)
        if (validArtifacts.size == artifacts.size) {
            onProgress(1f)
            return SeparationModel(vocals, accompaniment)
        }

        var completedBytes = validArtifacts.sumOf(ModelArtifact::size)
        onProgress((completedBytes.toFloat() / MODEL_TOTAL_SIZE).coerceIn(0f, 1f))
        for (artifact in artifacts) {
            if (isValid(artifact)) continue
            if (artifact.file.exists() && !artifact.file.delete()) {
                throw IllegalStateException("Could not remove the invalid cached separation model.")
            }

            val partial = File(artifact.file.parentFile, "${artifact.file.name}.part")
            download(artifact, partial, completedBytes, onProgress)
            if (!partial.renameTo(artifact.file)) {
                throw IllegalStateException("Could not save the separation model.")
            }
            completedBytes += artifact.size
        }

        onProgress(1f)
        return SeparationModel(vocals, accompaniment)
    }

    private fun download(
        artifact: ModelArtifact,
        partial: File,
        completedBytes: Long,
        onProgress: (Float) -> Unit,
    ) {
        val connection = (URL(artifact.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException(
                    "Could not download the separation model (HTTP ${connection.responseCode}).",
                )
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var bytesCopied = 0L
            connection.inputStream.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        bytesCopied += read
                        onProgress(
                            ((completedBytes + bytesCopied).toFloat() / MODEL_TOTAL_SIZE)
                                .coerceIn(0f, 1f),
                        )
                    }
                }
            }

            val hash = digest.digest().toHex()
            if (bytesCopied != artifact.size || hash != artifact.sha256) {
                throw IllegalStateException("The downloaded separation model failed its integrity check.")
            }
        } catch (e: Exception) {
            partial.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    private fun isValid(artifact: ModelArtifact): Boolean =
        artifact.file.isFile &&
            artifact.file.length() == artifact.size &&
            sha256(artifact.file) == artifact.sha256

    private fun removeLegacyUvrCache() {
        for (name in listOf(LEGACY_UVR_FILE, "$LEGACY_UVR_FILE.part")) {
            val legacy = File(directory, name)
            if (legacy.exists() && !legacy.delete()) {
                throw IllegalStateException("Could not remove the outdated separation model.")
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private data class ModelArtifact(
        val file: File,
        val url: String,
        val size: Long,
        val sha256: String,
    )

    companion object {
        private const val VOCALS_FILE = "vocals.int8.onnx"
        private const val ACCOMPANIMENT_FILE = "accompaniment.int8.onnx"
        const val MODEL_DOWNLOAD_STAGE = "Downloading AI models (50 MiB)"
        private const val VOCALS_URL =
            "https://huggingface.co/csukuangfj/sherpa-onnx-spleeter-2stems-int8/resolve/f315b4e699f7eab644977c7e69988733d877f6ee/vocals.int8.onnx"
        private const val ACCOMPANIMENT_URL =
            "https://huggingface.co/csukuangfj/sherpa-onnx-spleeter-2stems-int8/resolve/f315b4e699f7eab644977c7e69988733d877f6ee/accompaniment.int8.onnx"
        private const val VOCALS_SIZE = 26_238_864L
        private const val ACCOMPANIMENT_SIZE = 26_238_869L
        private const val MODEL_TOTAL_SIZE = VOCALS_SIZE + ACCOMPANIMENT_SIZE
        private const val VOCALS_SHA256 =
            "6e9721864c0c1a6d86eaae92de71637b2daeb3df769c9c536053b46be8dd10aa"
        private const val ACCOMPANIMENT_SHA256 =
            "53a96a0d1520b45b8f3cc53262e3725defb686fc3a17490932f050721f4583f1"
        private const val LEGACY_UVR_FILE = "UVR_MDXNET_1_9703.onnx"
    }
}
