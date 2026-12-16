package com.vocalload.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.File

class FfmpegTools(private val context: Context) {
    private val cacheDirectory = File(context.cacheDir, "exports")
    private val ffmpegDirectory = File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg")

    fun toMp3(input: File): File {
        require(input.isFile && input.length() > 0L) {
            "The vocal audio file is missing."
        }
        val output = File(cacheDirectory, "Vocalload-vocal.mp3")
        cacheDirectory.mkdirs()
        var firstFailure: Exception? = null
        try {
            val log = run(
                listOf(
                    "-nostdin", "-y", "-i", input.absolutePath, "-vn",
                    "-c:a", "libmp3lame", "-b:a", "192k", "-ar", "44100", "-ac", "2",
                    output.absolutePath,
                ),
                output,
            )
            if (isMp3(output)) return output
            firstFailure = IllegalStateException("FFmpeg output was not a valid MP3. $log")
        } catch (e: Exception) {
            if (e is FfmpegUnavailableException) throw e
            firstFailure = e
        }

        try {
            val log = run(
                listOf(
                    "-nostdin", "-y", "-i", input.absolutePath, "-vn",
                    "-c:a", "libmp3lame", "-q:a", "2", "-ar", "44100", "-ac", "2",
                    output.absolutePath,
                ),
                output,
            )
            if (isMp3(output)) return output
            throw IllegalStateException("FFmpeg output was not a valid MP3. $log")
        } catch (e: Exception) {
            output.delete()
            firstFailure?.let(e::addSuppressed)
            Log.e(TAG, "MP3 encoding failed after retry.", e)
            throw IllegalStateException(
                "Could not encode the vocal audio as MP3. ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
    }

    fun replaceAudio(video: File, vocalAudio: File): File {
        require(video.isFile && vocalAudio.isFile) {
            "The source video or separated vocal audio is missing."
        }
        val output = File(cacheDirectory, "Vocalload-vocal.mp4")
        cacheDirectory.mkdirs()
        val codec = try {
            videoCodec(video)
        } catch (e: Exception) {
            Log.w(TAG, "Could not inspect input video tracks; transcoding with FFmpeg.", e)
            null
        }
        var copyFailure: Exception? = null
        if (codec == "video/avc") {
            try {
                run(muxArguments(video, vocalAudio, output, transcodeVideo = false), output)
                validateMuxedVideo(output)
                return output
            } catch (e: Exception) {
                copyFailure = e
                Log.w(TAG, "FFmpeg stream-copy mux failed; retrying with H.264 video.", e)
            }
        }

        try {
            run(muxArguments(video, vocalAudio, output, transcodeVideo = true), output)
            validateMuxedVideo(output)
            return output
        } catch (e: Exception) {
            output.delete()
            copyFailure?.let(e::addSuppressed)
            Log.e(TAG, "FFmpeg vocal video mux failed.", e)
            throw IllegalStateException(
                "Could not create a compatible vocal video. ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
    }

    private fun muxArguments(
        video: File,
        vocalAudio: File,
        output: File,
        transcodeVideo: Boolean,
    ): List<String> = buildList {
        addAll(listOf(
            "-nostdin", "-y",
            "-i", video.absolutePath,
            "-i", vocalAudio.absolutePath,
            "-map", "0:v:0",
            "-map", "1:a:0",
        ))
        if (transcodeVideo) {
            addAll(
                listOf(
                    "-c:v", "libx264",
                    "-preset", "ultrafast",
                    "-threads", "2",
                    "-vf", "scale='min(720,trunc(iw/2)*2)':-2,format=yuv420p",
                    "-pix_fmt", "yuv420p",
                ),
            )
        } else {
            addAll(listOf("-c:v", "copy"))
        }
        addAll(
            listOf(
                "-c:a", "aac",
                "-b:a", "160k",
                "-ar", "44100",
                "-ac", "2",
                "-shortest",
                "-movflags", "+faststart",
                output.absolutePath,
            ),
        )
    }

    private fun run(arguments: List<String>, output: File): String {
        try {
            (context.applicationContext as VocalloadApp).awaitFfmpegInitialization()
        } catch (e: Exception) {
            throw FfmpegUnavailableException(
                "FFmpeg initialization failed: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
        val ffmpeg = listOf(
            File(ffmpegDirectory, "usr/bin/ffmpeg"),
            File(ffmpegDirectory, "ffmpeg"),
            File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/ffmpeg"),
        ).firstOrNull { it.isFile }
            ?: throw FfmpegUnavailableException(
                "The on-device FFmpeg executable was not found in ${ffmpegDirectory.absolutePath}.",
            )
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
        val processBuilder = ProcessBuilder(listOf(ffmpeg.absolutePath) + arguments)
            .redirectErrorStream(true)
        val environment = processBuilder.environment()
        val libraryPaths = listOf(
            File(ffmpegDirectory, "usr/lib").absolutePath,
            context.applicationInfo.nativeLibraryDir,
            environment["LD_LIBRARY_PATH"],
        ).filterNotNull().filter { it.isNotBlank() }.distinct()
        environment["LD_LIBRARY_PATH"] = libraryPaths.joinToString(File.pathSeparator)
        environment["TMPDIR"] = context.cacheDir.absolutePath
        environment["HOME"] = context.noBackupFilesDir.absolutePath

        val logTail = StringBuilder()
        val process = processBuilder.start()
        process.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (logTail.length + line.length > MAX_LOG_CHARS) {
                    logTail.delete(0, logTail.length / 2)
                }
                logTail.appendLine(line)
            }
        }
        val exitCode = process.waitFor()
        val detail = logTail.toString().trim().takeLast(MAX_LOG_CHARS)
        if (exitCode != 0 || !output.isFile || output.length() == 0L) {
            output.delete()
            val message = if (detail.isEmpty()) "FFmpeg failed with exit code $exitCode."
            else "FFmpeg failed: $detail"
            Log.e(TAG, message)
            throw IllegalStateException(message)
        }
        return detail
    }

    private fun videoCodec(video: File): String? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(video.absolutePath)
            return (0 until extractor.trackCount).firstNotNullOfOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.takeIf { it.startsWith("video/") }
            }
        } finally {
            extractor.release()
        }
    }

    private fun validateMuxedVideo(output: File) {
        check(output.isFile && output.length() > 0L) { "FFmpeg produced an empty video file." }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(output.absolutePath)
            val videoTracks = (0 until extractor.trackCount).count {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            val audioTracks = (0 until extractor.trackCount).count {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            check(videoTracks == 1 && audioTracks == 1) {
                "The output MP4 must contain exactly one video track and one audio track."
            }
        } finally {
            extractor.release()
        }
    }

    private fun isMp3(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        val header = ByteArray(3)
        file.inputStream().use { input ->
            if (input.read(header) < 3) return false
        }
        if (header[0] == 'I'.code.toByte() &&
            header[1] == 'D'.code.toByte() &&
            header[2] == '3'.code.toByte()
        ) return true
        return (header[0].toInt() and 0xff) == 0xff &&
            (header[1].toInt() and 0xe0) == 0xe0
    }

    private companion object {
        const val TAG = "FfmpegTools"
        const val MAX_LOG_CHARS = 4_000
    }
}

class FfmpegUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
