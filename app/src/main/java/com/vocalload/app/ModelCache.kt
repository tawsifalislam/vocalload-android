package com.vocalload.app

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class ModelCache(context: Context) {
    private val model = File(context.filesDir, MODEL_FILE)

    fun isCached(): Boolean =
        model.isFile && model.length() == MODEL_SIZE && sha256(model) == MODEL_SHA256

    fun ensureAvailable(onProgress: (Float) -> Unit): File {
        if (isCached()) {
            onProgress(1f)
            return model
        }
        if (model.exists() && !model.delete()) {
            throw IllegalStateException("Could not remove the invalid cached separation model.")
        }

        val partial = File(model.parentFile, "$MODEL_FILE.part")
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Could not download the separation model (HTTP ${connection.responseCode}).")
            }
            val total = connection.contentLengthLong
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
                        val progressSize = if (total > 0) total else MODEL_SIZE
                        onProgress((bytesCopied.toFloat() / progressSize).coerceIn(0f, 1f))
                    }
                }
            }
            if (bytesCopied != MODEL_SIZE ||
                digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) } != MODEL_SHA256
            ) {
                partial.delete()
                throw IllegalStateException("The downloaded separation model failed its integrity check.")
            }
        } finally {
            connection.disconnect()
        }

        if (model.exists() && !model.delete()) {
            partial.delete()
            throw IllegalStateException("Could not replace the cached separation model.")
        }
        if (!partial.renameTo(model)) {
            partial.delete()
            throw IllegalStateException("Could not save the separation model.")
        }
        onProgress(1f)
        return model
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

    private companion object {
        const val MODEL_FILE = "UVR_MDXNET_1_9703.onnx"
        const val MODEL_URL =
            "https://huggingface.co/tawsifalislam/vocalload-models/resolve/main/UVR_MDXNET_1_9703.onnx"
        const val MODEL_SIZE = 29_704_740L
        const val MODEL_SHA256 = "1edd6f6891afd845cdc5b325d008075007ccffa6965861ae88411396d60fcc03"
    }
}
