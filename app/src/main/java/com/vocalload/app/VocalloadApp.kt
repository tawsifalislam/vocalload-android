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
                FFmpeg.getInstance().init(this)
            } catch (e: Exception) {
                recordInitializationFailure(e)
            } catch (e: LinkageError) {
                recordInitializationFailure(e)
            } finally {
                initializationComplete.countDown()
            }
        }, "vocalload-downloader-init").start()
    }

    fun awaitDownloaderInitialization() {
        try {
            initializationComplete.await()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while initializing the downloader.", e)
        }
        initializationError?.let { throw IllegalStateException(it) }
    }

    private fun recordInitializationFailure(error: Throwable) {
        val details = generateSequence(error) { it.cause }
            .mapNotNull { it.message?.takeIf(String::isNotBlank) }
            .distinct()
            .joinToString(": ")
            .ifBlank { error.javaClass.simpleName }
        initializationError = details
        Log.e(TAG, "Failed to initialize YoutubeDL/FFmpeg: $details", error)
    }

    companion object {
        private const val TAG = "VocalloadApp"
        private val initializationComplete = CountDownLatch(1)

        @Volatile
        var initializationError: String? = null
    }
}
