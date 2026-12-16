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
                // v2.1: restore the v1.4 FFmpeg init so yt-dlp can merge
                // DASH video+audio (Facebook). Failure here must not block
                // progressive downloads, so it is logged, not recorded.
                try {
                    FFmpeg.getInstance().init(this)
                } catch (e: Exception) {
                    Log.w(TAG, "FFmpeg init failed; DASH merging unavailable.", e)
                } catch (e: LinkageError) {
                    Log.w(TAG, "FFmpeg init failed; DASH merging unavailable.", e)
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

    private fun recordInitializationFailure(error: Throwable) {
        val details = generateSequence(error) { it.cause }
            .mapNotNull { it.message?.takeIf(String::isNotBlank) }
            .distinct()
            .joinToString(": ")
            .ifBlank { error.javaClass.simpleName }
        initializationError = details
        Log.e(TAG, "Failed to initialize YoutubeDL: $details", error)
    }

    companion object {
        private const val TAG = "VocalloadApp"
        private val downloaderInitializationComplete = CountDownLatch(1)

        @Volatile
        var initializationError: String? = null
    }
}
