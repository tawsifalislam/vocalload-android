package com.vocalload.app

import android.app.Application
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import java.util.concurrent.CountDownLatch

class VocalloadApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Thread({
            try {
                FFmpeg.getInstance().init(this)
            } catch (e: Exception) {
                recordFfmpegInitializationFailure(e)
            } catch (e: LinkageError) {
                recordFfmpegInitializationFailure(e)
            } finally {
                ffmpegInitializationComplete.countDown()
            }
        }, "vocalload-ffmpeg-init").start()
        Thread({
            try {
                YoutubeDL.getInstance().init(this)
                try {
                    YoutubeDL.getInstance().updateYoutubeDL(
                        this,
                        YoutubeDL.UpdateChannel.STABLE,
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to update yt-dlp; continuing with the installed version.", e)
                } catch (e: LinkageError) {
                    Log.w(TAG, "yt-dlp update is unavailable; continuing with the installed version.", e)
                }
            } catch (e: Exception) {
                recordInitializationFailure(e)
            } catch (e: LinkageError) {
                recordInitializationFailure(e)
            } finally {
                downloaderInitializationComplete.countDown()
            }
        }, "vocalload-downloader-init").start()
    }

    fun awaitDownloaderInitialization() {
        try {
            downloaderInitializationComplete.await()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while initializing the downloader.", e)
        }
        initializationError?.let { throw IllegalStateException(it) }
    }

    fun awaitFfmpegInitialization() {
        try {
            ffmpegInitializationComplete.await()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while initializing FFmpeg.", e)
        }
        ffmpegInitializationError?.let { throw IllegalStateException(it) }
    }

    private fun recordInitializationFailure(error: Throwable) {
        val details = generateSequence(error) { it.cause }
            .mapNotNull { it.message?.takeIf(String::isNotBlank) }
            .distinct()
            .joinToString(": ")
            .ifBlank { error.javaClass.simpleName }
        initializationError = details
        Log.e(TAG, "Failed to initialize YoutubeDL: $details", error)
    }

    private fun recordFfmpegInitializationFailure(error: Throwable) {
        val details = generateSequence(error) { it.cause }
            .mapNotNull { it.message?.takeIf(String::isNotBlank) }
            .distinct()
            .joinToString(": ")
            .ifBlank { error.javaClass.simpleName }
        ffmpegInitializationError = details
        Log.e(TAG, "Failed to initialize FFmpeg: $details", error)
    }

    companion object {
        private const val TAG = "VocalloadApp"
        private val downloaderInitializationComplete = CountDownLatch(1)
        private val ffmpegInitializationComplete = CountDownLatch(1)

        @Volatile
        var initializationError: String? = null

        @Volatile
        private var ffmpegInitializationError: String? = null
    }
}
