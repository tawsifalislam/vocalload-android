package com.vocalload.app

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class SeparationModel(
    val uvr: File,
)

/**
 * UVR MDX-Net model (UVR_MDXNET_1_9703), the model that removed music
 * correctly on-device in v1.2-v1.7. The Spleeter int8 pair used in
 * v1.8-v2.1 returns garbage-scale samples with sherpa-onnx 2.0.4, so
 * the saved audio still contained the background music.
 */
class ModelCache(context: Context) {
    private val directory = context.filesDir
    private val model = File(directory, MODEL_FILE)

    fun isCached(): Boolean = isValid()

    fun ensureAvailable(onProgress: (Float) -> Unit): SeparationModel {
        removeLegacySpleeterCache()
        if (isValid()) {
            onProgress(1f)
            return SeparationModel(model)
        }
        if (model.exists() && !model.delete()) {
            throw IllegalStateException("Could not remove the invalid cached separation model.")
        }
        val partial = File(directory, "$MODEL_FILE.part")
        download(partial, onProgress)
        if (!partial.renameTo(model)) {
            partial.delete()
            throw IllegalStateException("Could not save the separation model.")
        }
        onProgress(1f)
        return SeparationModel(model)
    }

    private fun download(partial: File, onProgress: (Float) -> Unit) {
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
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
                        onProgress((bytesCopied.toFloat() / MODEL_SIZE).coerceIn(0f, 1f))
                    }
                }
            }
            val hash = digest.digest().joinToString("") { byte ->
                "%02x".format(byte.toInt() and 0xff)
            }
            if (bytesCopied != MODEL_SIZE || hash != MODEL_SHA256) {
                throw IllegalStateException("The downloaded separation model failed its integrity check.")
            }
        } catch (e: Exception) {
            partial.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    private fun isValid(): Boolean =
        model.isFile && model.length() == MODEL_SIZE && sha256(model) == MODEL_SHA256

    private fun removeLegacySpleeterCache() {
        for (name in LEGACY_SPLEETER_FILES) {
            val legacy = File(directory, name)
            if (legacy.exists()) legacy.delete()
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
        return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    companion object {
        private const val MODEL_FILE = "UVR_MDXNET_1_9703.onnx"
        const val MODEL_DOWNLOAD_STAGE = "Downloading AI model (28 MiB)"
        private const val MODEL_URL =
            "https://huggingface.co/tawsifalislam/vocalload-models/resolve/main/UVR_MDXNET_1_9703.onnx"
        private const val MODEL_SIZE = 29_704_740L
        private const val MODEL_SHA256 =
            "1edd6f6891afd845cdc5b325d008075007ccffa6965861ae88411396d60fcc03"
        private val LEGACY_SPLEETER_FILES = listOf(
            "vocals.int8.onnx",
            "vocals.int8.onnx.part",
            "accompaniment.int8.onnx",
            "accompaniment.int8.onnx.part",
        )
    }
}
