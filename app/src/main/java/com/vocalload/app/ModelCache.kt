package com.vocalload.app

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class SeparationModel(
    val vocals: File,
)

/**
 * Spleeter 2-stems vocals model (fp16 weights), run directly through
 * ONNX Runtime with our own STFT/mask/iSTFT in native code.
 *
 * History: sherpa-onnx's Spleeter post-processing returns garbage-scale
 * spikes for both fp16 and int8 models (v1.8-v2.1 music remained), and
 * sherpa's UVR MDX-Net route is far too slow on the Realme C11
 * (v2.2: 33% after 1:53:56). Direct ORT Spleeter vocal-only measured
 * ~44x faster than sherpa UVR on a desktop VM with clean output.
 * Only the vocals model is needed: accompaniment magnitude is estimated
 * as max(mix - vocals, 0) for the Wiener mask.
 *
 * TODO before release: mirror vocals.fp16.onnx to
 * tawsifalislam/vocalload-models and point MODEL_URL there.
 */
class ModelCache(context: Context) {
    private val directory = context.filesDir
    private val model = File(directory, MODEL_FILE)

    fun isCached(): Boolean = isValid()

    fun ensureAvailable(onProgress: (Float) -> Unit): SeparationModel {
        removeLegacyCache()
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

    private fun removeLegacyCache() {
        for (name in LEGACY_FILES) {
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
        private const val MODEL_FILE = "vocals.fp16.onnx"
        const val MODEL_DOWNLOAD_STAGE = "Downloading AI model (19 MiB)"
        private const val MODEL_URL =
            "https://huggingface.co/csukuangfj/sherpa-onnx-spleeter-2stems-fp16/resolve/main/vocals.fp16.onnx"
        private const val MODEL_SIZE = 19_681_017L
        private const val MODEL_SHA256 =
            "24cef84aedcd1fe87c0b743ef3370ad34dc1fabf6c9014d6128a75a538c7b668"
        private val LEGACY_FILES = listOf(
            "UVR_MDXNET_1_9703.onnx",
            "UVR_MDXNET_1_9703.onnx.part",
            "vocals.int8.onnx",
            "vocals.int8.onnx.part",
            "accompaniment.int8.onnx",
            "accompaniment.int8.onnx.part",
            "accompaniment.fp16.onnx",
            "accompaniment.fp16.onnx.part",
        )
    }
}
