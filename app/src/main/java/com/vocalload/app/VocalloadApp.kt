package com.vocalload.app

import android.app.Application
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL

class VocalloadApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            YoutubeDL.getInstance().init(this)
            FFmpeg.getInstance().init(this)
        } catch (e: Exception) {
            initializationError = e.message ?: "Downloader initialization failed"
        }
    }

    companion object {
        @Volatile
        var initializationError: String? = null
    }
}
