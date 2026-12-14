package com.vocalload.app

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.util.UUID

class VideoDownloader(private val context: Context) {
    private val outputDirectory = File(context.cacheDir, "downloads").apply { mkdirs() }

    fun download(url: String, onProgress: (Float) -> Unit): File {
        require(url.isValidSupportedVideoUrl()) {
            "Enter a valid YouTube, Facebook, Instagram, Threads, TikTok, or X video link."
        }
        try {
            (context.applicationContext as VocalloadApp).awaitDownloaderInitialization()
        } catch (e: Exception) {
            throw IllegalStateException(
                "Downloader setup failed: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
        val uri = Uri.parse(url.trim())
        require(uri.scheme.equals("https", ignoreCase = true) ||
            uri.scheme.equals("http", ignoreCase = true)
        ) { "Use an HTTP or HTTPS video link." }
        var lastFailure: Exception? = null
        repeat(DOWNLOAD_ATTEMPTS) { attempt ->
            try {
                return downloadOnce(uri, onProgress)
            } catch (e: Exception) {
                lastFailure = e
                if (!NetworkErrors.isNetworkFailure(e) || attempt == DOWNLOAD_ATTEMPTS - 1) {
                    throw e
                }
                Log.w(TAG, "Network failure downloading ${uri.host}; retrying attempt ${attempt + 2}.", e)
                Thread.sleep(RETRY_BACKOFF_MS * (attempt + 1))
            }
        }
        throw lastFailure ?: IllegalStateException("The download could not be completed.")
    }

    private fun downloadOnce(uri: Uri, onProgress: (Float) -> Unit): File {
        val workDirectory = File(outputDirectory, UUID.randomUUID().toString()).apply { mkdirs() }
        val normalized = uri.toString()
        val outputTemplate = File(workDirectory, "%(id)s.%(ext)s").absolutePath
        fun request(format: String) = YoutubeDLRequest(normalized).apply {
            addOption("--no-playlist")
            addOption("--match-filter", "duration <= 600")
            addOption("--max-filesize", "50M")
            addOption("--no-warnings")
            addOption("--retries", "10")
            addOption("--fragment-retries", "10")
            addOption("--socket-timeout", "30")
            addOption("--extractor-retries", "3")
            addOption("-f", format)
            addOption("-o", outputTemplate)
        }
        fun execute(format: String) {
            YoutubeDL.getInstance().execute(request(format)) { percent, _, _ ->
                onProgress((percent / 100f).coerceIn(0f, 1f))
            }
        }
        try {
            execute(
                "bestvideo[height<=480][ext=mp4]+bestaudio[ext=m4a]/best[height<=480][ext=mp4]/best[height<=480]",
            )
        } catch (firstFailure: Exception) {
            try {
                execute("best[height<=480]/bestvideo[height<=480]+bestaudio/best[height<=480]")
            } catch (fallbackFailure: Exception) {
                val platform = platformName(uri.host.orEmpty())
                if (platform != null &&
                    (requiresLogin(firstFailure) || requiresLogin(fallbackFailure))
                ) {
                    workDirectory.deleteRecursively()
                    throw IllegalStateException(
                        "$platform blocked this video behind a login wall. Try a public link.",
                        fallbackFailure,
                    )
                }
                if (NetworkErrors.isNetworkFailure(firstFailure)) {
                    workDirectory.deleteRecursively()
                    throw firstFailure
                }
                workDirectory.deleteRecursively()
                throw fallbackFailure
            }
        }
        val downloaded = workDirectory.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") }
            ?.maxByOrNull(File::lastModified)
            ?: throw IllegalStateException("The download finished without producing a video file.")

        if (downloaded.length() > MAX_DOWNLOAD_BYTES) {
            downloaded.delete()
            throw IllegalArgumentException("This video is over the 50 MB free download limit.")
        }
        if (downloaded.length() == 0L) {
            downloaded.delete()
            throw IllegalStateException("The downloaded video is empty.")
        }
        val durationMs = MediaMetadataRetriever().use { retriever ->
            retriever.setDataSource(downloaded.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } ?: run {
            downloaded.delete()
            throw IllegalArgumentException("Could not read the downloaded video's duration.")
        }
        if (durationMs > MAX_DURATION_MS) {
            downloaded.delete()
            throw IllegalArgumentException("This video is longer than the 10-minute free limit.")
        }
        return downloaded
    }

    private companion object {
        const val TAG = "VideoDownloader"
        const val DOWNLOAD_ATTEMPTS = 3
        const val RETRY_BACKOFF_MS = 750L
        const val MAX_DOWNLOAD_BYTES = 50L * 1024 * 1024
        const val MAX_DURATION_MS = 10L * 60 * 1000

        fun platformName(host: String): String? = when {
            host.equals("youtube.com", ignoreCase = true) ||
                host.endsWith(".youtube.com", ignoreCase = true) ||
                host.equals("youtu.be", ignoreCase = true) -> "YouTube"
            host.equals("facebook.com", ignoreCase = true) ||
                host.endsWith(".facebook.com", ignoreCase = true) ||
                host.equals("fb.watch", ignoreCase = true) -> "Facebook"
            host.equals("instagram.com", ignoreCase = true) ||
                host.endsWith(".instagram.com", ignoreCase = true) ||
                host.equals("instagr.am", ignoreCase = true) -> "Instagram"
            host.equals("threads.net", ignoreCase = true) ||
                host.endsWith(".threads.net", ignoreCase = true) ||
                host.equals("threads.com", ignoreCase = true) ||
                host.endsWith(".threads.com", ignoreCase = true) -> "Threads"
            host.equals("tiktok.com", ignoreCase = true) ||
                host.endsWith(".tiktok.com", ignoreCase = true) -> "TikTok"
            host.equals("x.com", ignoreCase = true) ||
                host.endsWith(".x.com", ignoreCase = true) ||
                host.equals("twitter.com", ignoreCase = true) ||
                host.endsWith(".twitter.com", ignoreCase = true) -> "X"
            else -> null
        }

        fun requiresLogin(error: Throwable): Boolean {
            val details = generateSequence(error) { it.cause }
                .mapNotNull { it.message }
                .joinToString(" ")
                .lowercase()
            return listOf("login", "log in", "sign in", "sign-in", "authentication", "cookies")
                .any(details::contains)
        }
    }
}

internal object NetworkErrors {
    private const val FRIENDLY_MESSAGE = "Network problem — check internet and try again"
    private val NETWORK_MARKERS = listOf(
        "network is unreachable",
        "errno 101",
        "unexpected end of stream",
        "connection reset",
        "connection refused",
        "timed out",
        "timeout",
        "socket",
        "unexpected eof",
        "remote host",
        "no route to host",
        "temporary failure",
        "unable to resolve host",
        "failed to connect",
        "http error 5",
    )

    fun isNetworkFailure(error: Throwable): Boolean {
        val details = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
            .lowercase()
        return NETWORK_MARKERS.any(details::contains)
    }

    fun userMessage(error: Throwable): String =
        if (isNetworkFailure(error)) FRIENDLY_MESSAGE
        else error.message ?: "Processing failed. No output was saved."
}
