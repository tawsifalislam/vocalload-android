package com.vocalload.app

import android.content.Context
import java.io.File

class FfmpegTools(private val context: Context) {
    private val cacheDirectory = File(context.cacheDir, "exports")
    private val ffmpeg = File(
        context.noBackupFilesDir,
        "youtubedl-android/packages/ffmpeg/ffmpeg",
    )

    fun toMp3(input: File): File {
        require(input.isFile && input.length() > 0L) {
            "The vocal audio file is missing."
        }
        val output = File(cacheDirectory, "Vocalload-vocal.mp3")
        cacheDirectory.mkdirs()
        run(
            listOf(
                "-nostdin", "-y", "-i", input.absolutePath, "-vn",
                "-codec:a", "libmp3lame", "-q:a", "2", output.absolutePath,
            ),
            output,
        )
        return output
    }

    fun replaceAudio(video: File, vocalAudio: File): File {
        require(video.isFile && vocalAudio.isFile) {
            "The source video or separated vocal audio is missing."
        }
        val output = File(cacheDirectory, "Vocalload-vocal.mp4")
        cacheDirectory.mkdirs()
        run(
            listOf(
                "-nostdin", "-y", "-i", video.absolutePath, "-i", vocalAudio.absolutePath,
                "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy", "-c:a", "aac",
                "-shortest", "-movflags", "+faststart", output.absolutePath,
            ),
            output,
        )
        return output
    }

    private fun run(arguments: List<String>, output: File) {
        try {
            (context.applicationContext as VocalloadApp).awaitFfmpegInitialization()
        } catch (e: Exception) {
            throw FfmpegUnavailableException(
                "FFmpeg initialization failed: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
        if (!ffmpeg.isFile) {
            throw FfmpegUnavailableException(
                "The on-device FFmpeg executable is missing at ${ffmpeg.absolutePath}.",
            )
        }
        if (!ffmpeg.canExecute() && !ffmpeg.setExecutable(true, true)) {
            throw FfmpegUnavailableException(
                "The on-device FFmpeg executable is not runnable at ${ffmpeg.absolutePath}.",
            )
        }
        if (!ffmpeg.canExecute()) {
            throw FfmpegUnavailableException(
                "The on-device FFmpeg executable has no execute permission at ${ffmpeg.absolutePath}.",
            )
        }

        output.delete()
        val process = ProcessBuilder(listOf(ffmpeg.absolutePath) + arguments)
            .redirectErrorStream(true)
            .start()
        val logTail = StringBuilder()
        process.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (logTail.length + line.length > MAX_LOG_CHARS) {
                    logTail.delete(0, logTail.length / 2)
                }

                logTail.appendLine(line)
            }
        }
        val exitCode = process.waitFor()
        if (exitCode != 0 || !output.isFile || output.length() == 0L) {
            output.delete()
            val detail = logTail.toString().trim().takeLast(MAX_LOG_CHARS)
            throw IllegalStateException(
                if (detail.isEmpty()) "FFmpeg failed with exit code $exitCode."
                else "FFmpeg failed: $detail",
            )
        }
    }

    private companion object {
        const val MAX_LOG_CHARS = 4_000
    }
}

class FfmpegUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
