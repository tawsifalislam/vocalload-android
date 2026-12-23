package com.vocalload.app

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class SeparationModel(
    val vocals: File,
    /** Spleeter model, only present for Balanced mode. */
    val spleeter: File? = null,
)

/**
 * MRX dialogue/music/effects model (int8 weights), run directly
 * through ONNX Runtime with our own STFT/mask/iSTFT in native code
 * (see vocalload_sep.cpp header for the bake-off evidence).
 *
 * v3.0 replaced Spleeter: music remained audible behind talking
 * voice and stronger masking thinned the voice. SCNet measured best
 * but needs ~1.1 GB native RAM (impossible on the Realme C11);
 * MRX in 3 s chunks with graph optimization disabled fits.
 *
 * Balanced mode additionally uses the old Spleeter vocals model (v2.9 Fast
 * pipeline) TF-combined with MRX. It is downloaded ONLY when a
 * Balanced job runs (19 MiB extra, once); Fast and High
 * specsub never download it. Users upgrading from v2.8/v2.9 still
 * have vocals.fp16.onnx cached, so for them it costs 0 download —
 * which is why it is no longer in LEGACY_FILES below.
 *
 * Models: MRX by Darius Petermann, Gordon Wichern, Zhong-Qiu Wang
 * and Jonathan Le Roux (MERL), MIT license; int8 ONNX export and
 * compaction by audiojs (huggingface.co/audiojs/mrx). Spleeter by
 * Deezer (MIT); fp16 ONNX export by csukuangfj (sherpa-onnx).
 */
class ModelCache(context: Context) {
    private val directory = context.filesDir
    private val model = File(directory, MODEL_FILE)
    private val spleeterModel = File(directory, SPLEETER_FILE)

    fun isCached(needSpleeter: Boolean = false): Boolean =
        isValid(model, MODEL_SIZE, MODEL_SHA256) &&
            (!needSpleeter || isValid(spleeterModel, SPLEETER_SIZE, SPLEETER_SHA256))

    /** Stage label sized to what actually has to download. */
    fun downloadStage(needSpleeter: Boolean): String {
        var missing = 0L
        if (!isValid(model, MODEL_SIZE, MODEL_SHA256)) missing += MODEL_SIZE
        if (needSpleeter && !isValid(spleeterModel, SPLEETER_SIZE, SPLEETER_SHA256)) {
            missing += SPLEETER_SIZE
        }
        val mib = (missing + 512 * 1024) / (1024 * 1024)
        return "Downloading AI model ($mib MiB)"
    }

    fun ensureAvailable(
        needSpleeter: Boolean = false,
        onProgress: (Float) -> Unit,
    ): SeparationModel {
        removeLegacyCache()
        val jobs = mutableListOf<ModelJob>()
        if (!isValid(model, MODEL_SIZE, MODEL_SHA256)) {
            jobs += ModelJob(model, MODEL_URL, MODEL_SIZE, MODEL_SHA256)
        }
        if (needSpleeter && !isValid(spleeterModel, SPLEETER_SIZE, SPLEETER_SHA256)) {
            jobs += ModelJob(spleeterModel, SPLEETER_URL, SPLEETER_SIZE, SPLEETER_SHA256)
        }
        val totalBytes = jobs.sumOf { it.size }.coerceAtLeast(1L)
        var doneBytes = 0L
        for (job in jobs) {
            if (job.file.exists() && !job.file.delete()) {
                throw IllegalStateException("Could not remove the invalid cached separation model.")
            }
            val partial = File(directory, "${job.file.name}.part")
            val base = doneBytes
            download(job, partial) { fraction ->
                onProgress(((base + fraction * job.size) / totalBytes).toFloat().coerceIn(0f, 1f))
            }
            if (!partial.renameTo(job.file)) {
                partial.delete()
                throw IllegalStateException("Could not save the separation model.")
            }
            doneBytes += job.size
        }
        onProgress(1f)
        return SeparationModel(model, if (needSpleeter) spleeterModel else null)
    }

    private data class ModelJob(
        val file: File,
        val url: String,
        val size: Long,
        val sha256: String,
    )

    private fun download(job: ModelJob, partial: File, onProgress: (Float) -> Unit) {
        val connection = (URL(job.url).openConnection() as HttpURLConnection).apply {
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
                        onProgress((bytesCopied.toFloat() / job.size).coerceIn(0f, 1f))
                    }
                }
            }
            val hash = digest.digest().joinToString("") { byte ->
                "%02x".format(byte.toInt() and 0xff)
            }
            if (bytesCopied != job.size || hash != job.sha256) {
                throw IllegalStateException("The downloaded separation model failed its integrity check.")
            }
        } catch (e: Exception) {
            partial.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    private fun isValid(file: File, size: Long, sha256: String): Boolean =
        file.isFile && file.length() == size && sha256(file) == sha256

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
        private const val MODEL_FILE = "mrx.int8.onnx"
        private const val MODEL_URL =
            "https://huggingface.co/audiojs/mrx/resolve/main/mrx.int8.onnx"
        private const val MODEL_SIZE = 31_287_081L
        private const val MODEL_SHA256 =
            "d876c92d224f5d8cd2207d528b23369da895a6de71fb24132416fcb16f9f8424"
        // Spleeter vocals (Balanced mode only). Same file, URL
        // and hash v2.3-v2.9 shipped with.
        private const val SPLEETER_FILE = "vocals.fp16.onnx"
        private const val SPLEETER_URL =
            "https://huggingface.co/csukuangfj/sherpa-onnx-spleeter-2stems-fp16/resolve/main/vocals.fp16.onnx"
        private const val SPLEETER_SIZE = 19_681_017L
        private const val SPLEETER_SHA256 =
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
