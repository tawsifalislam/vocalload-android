package com.vocalload.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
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
                return downloadOnce(resolveVideoUrl(uri), uri, onProgress)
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

    private fun downloadOnce(uri: Uri, originalUri: Uri, onProgress: (Float) -> Unit): File {
        val workDirectory = File(outputDirectory, UUID.randomUUID().toString()).apply { mkdirs() }
        val normalized = uri.toString()
        val outputTemplate = File(workDirectory, "%(id)s.%(ext)s").absolutePath
        fun request(format: String?) = YoutubeDLRequest(normalized).apply {
            addOption("--no-playlist")
            addOption("--match-filter", "duration <= 600")
            addOption("--max-filesize", "50M")
            addOption("--no-warnings")
            addOption("--retries", "10")
            addOption("--fragment-retries", "10")
            addOption("--socket-timeout", "30")
            addOption("--extractor-retries", "3")
            if (format != null) addOption("-f", format)
            addOption("-o", outputTemplate)
        }
        fun execute(format: String?) {
            YoutubeDL.getInstance().execute(request(format)) { percent, _, _ ->
                onProgress((percent / 100f).coerceIn(0f, 1f))
            }
        }
        try {
            val formats = listOf(
                PREFERRED_PROGRESSIVE_MP4_FORMAT,
                "best[ext=mp4][vcodec^=avc1][acodec!=none]/" +
                    "best[ext=mp4][vcodec^=hev1][acodec!=none]/" +
                    "best[ext=mp4][vcodec^=hvc1][acodec!=none]",
                "best[ext=mp4][vcodec!=none][acodec!=none]",
            )
            var extractionFailure: Exception? = null
            for ((index, format) in formats.withIndex()) {
                try {
                    execute(format)
                    extractionFailure = null
                    break
                } catch (failure: Exception) {
                    if (requiresLogin(failure)) {
                        val platform = platformName(originalUri.host.orEmpty())
                        if (platform != null) {
                            throw IllegalStateException(
                                "$platform blocked this video behind a login wall. Try a public link.",
                                failure,
                            )
                        }
                    }
                    limitFailureMessage(failure)?.let { message ->
                        throw IllegalArgumentException(message, failure)
                    }
                    if (NetworkErrors.isNetworkFailure(failure) ||
                        !isFormatOrExtractionFailure(failure) ||
                        index == formats.lastIndex
                    ) {
                        throw friendlyExtractionFailure(failure)
                    }
                    extractionFailure = failure
                    workDirectory.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
                    Log.w(TAG, "Video format selection failed; retrying with a broader selector.", failure)
                }
            }
            if (extractionFailure != null) throw friendlyExtractionFailure(extractionFailure)
        } catch (failure: Exception) {
            workDirectory.deleteRecursively()
            throw failure
        }
        val downloaded = workDirectory.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") }
            ?.maxByOrNull(File::lastModified)
            ?: throw IllegalStateException("The download finished without producing a video file.")

        try {
            require(downloaded.extension.equals("mp4", ignoreCase = true)) {
                "The downloader did not produce the required progressive MP4 format."
            }
            validateProgressiveMp4(downloaded)
        } catch (e: Exception) {
            downloaded.delete()
            workDirectory.deleteRecursively()
            throw e
        }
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

    private fun validateProgressiveMp4(file: File) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val videoMimes = (0 until extractor.trackCount).mapNotNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.takeIf { it.startsWith("video/") }
            }
            val audioTrackCount = (0 until extractor.trackCount).count { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            }
            require(videoMimes.isNotEmpty() && audioTrackCount > 0) {
                "The downloaded MP4 must contain progressive video and audio tracks."
            }
            require(videoMimes.any { it == "video/avc" || it == "video/hevc" }) {
                "The downloaded MP4 uses an unsupported video codec: ${videoMimes.joinToString()}."
            }
        } finally {
            extractor.release()
        }
    }

    private companion object {
        const val TAG = "VideoDownloader"
        const val DOWNLOAD_ATTEMPTS = 3
        const val RETRY_BACKOFF_MS = 750L
        const val MAX_DOWNLOAD_BYTES = 50L * 1024 * 1024
        const val MAX_DURATION_MS = 10L * 60 * 1000
        const val RESOLVE_TIMEOUT_MS = 5_000
        const val PREFERRED_PROGRESSIVE_MP4_FORMAT =
            "best[ext=mp4][vcodec^=avc1][acodec!=none][height<=480]/" +
                "best[ext=mp4][vcodec^=avc1][acodec!=none][height<=720]/" +
                "best[ext=mp4][vcodec^=avc1][acodec!=none]/" +
                "best[ext=mp4][vcodec^=hev1][acodec!=none][height<=480]/" +
                "best[ext=mp4][vcodec^=hvc1][acodec!=none][height<=480]/" +
                "best[ext=mp4][vcodec^=hev1][acodec!=none]/" +
                "best[ext=mp4][vcodec^=hvc1][acodec!=none]"

        fun resolveVideoUrl(uri: Uri): Uri {
            val host = uri.host.orEmpty().lowercase()
            val isFacebookShare = host == "facebook.com" || host.endsWith(".facebook.com")
            val isFbWatch = host == "fb.watch"
            if (!isFacebookShare && !isFbWatch) return stripTrackingParameters(uri)
            if (isFacebookShare && !uri.path.orEmpty().contains("/share/")) {
                return stripTrackingParameters(uri)
            }
            return try {
                val connection = (URL(uri.toString()).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = RESOLVE_TIMEOUT_MS
                    readTimeout = RESOLVE_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36",
                    )
                }
                try {
                    val responseCode = connection.responseCode
                    if (responseCode !in 200..399) {
                        throw IllegalStateException("Facebook link resolution returned HTTP $responseCode.")
                    }
                    stripTrackingParameters(Uri.parse(connection.url.toString()))
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not resolve Facebook share URL; using the original link.", e)
                uri
            }
        }

        fun stripTrackingParameters(uri: Uri): Uri {
            val builder = uri.buildUpon().clearQuery()
            uri.queryParameterNames
                .filterNot { it.equals("rdid", ignoreCase = true) || it.equals("share_url", ignoreCase = true) }
                .forEach { name ->
                    uri.getQueryParameters(name).forEach { value -> builder.appendQueryParameter(name, value) }
                }
            return builder.build()
        }

        fun isFormatOrExtractionFailure(error: Throwable): Boolean {
            val details = errorDetails(error)
            if (NetworkErrors.isNetworkFailure(error) || isLimitFailure(details) ||
                listOf("login required", "authentication required", "sign in", "log in")
                    .any(details::contains)
            ) return false
            return listOf(
                "requested format is not available",
                "no suitable formats",
                "no formats found",
                "no video formats found",
                "format is not available",
                "unable to extract",
                "failed to extract",
                "extraction failed",
                "no video could be found",
                "unsupported url",
                "extractor error",
                "error: [",
            ).any(details::contains)
        }

        fun friendlyExtractionFailure(error: Exception): Exception =
            if (isFormatOrExtractionFailure(error)) {
                IllegalStateException(
                    "ভিডিওটি ডাউনলোড করা যাচ্ছে না। ভিডিও ফাইলটি আপলোড করে চেষ্টা করুন। " +
                        "Unable to extract this video; please upload the video file instead.",
                    error,
                )
            } else {
                error
            }

        fun isLimitFailure(details: String): Boolean =
            listOf(
                "duration",
                "longer than",
                "max-filesize",
                "maximum file size",
                "file is larger",
                "50 mb",
                "10-minute",
            ).any(details::contains)

        fun limitFailureMessage(error: Throwable): String? {
            val details = errorDetails(error)
            return when {
                listOf("max-filesize", "file size", "filesize", "50m", "50 mb", "too large")
                    .any(details::contains) ->
                    "This video is over the 50 MB free download limit."
                listOf("duration", "longer than", "maximum duration", "600 seconds")
                    .any(details::contains) ->
                    "This video is longer than the 10-minute free limit."
                else -> null
            }
        }

        fun errorDetails(error: Throwable): String =
            generateSequence(error) { it.cause }
                .mapNotNull { it.message }
                .joinToString(" ")
                .lowercase()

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
            val details = errorDetails(error)
            return listOf(
                "login required",
                "log in to view",
                "login to view",
                "sign in to view",
                "sign-in required",
                "authentication required",
                "requires authentication",
                "only available to logged-in users",
                "only available to logged in users",
                "log in to confirm",
                "sign in to confirm",
                "use --cookies",
                "cookies are required",
            ).any(details::contains)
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
        else if (VideoDownloaderErrorMessages.isExtractorFailure(error)) EXTRACTOR_FRIENDLY_MESSAGE
        else error.message ?: "Processing failed. No output was saved."

    private const val EXTRACTOR_FRIENDLY_MESSAGE =
        "ভিডিওটি ডাউনলোড করা যাচ্ছে না। ভিডিও ফাইলটি আপলোড করে চেষ্টা করুন। " +
            "Unable to extract this video; please upload the video file instead."

    private object VideoDownloaderErrorMessages {
        fun isExtractorFailure(error: Throwable): Boolean {
            val details = generateSequence(error) { it.cause }
                .mapNotNull { it.message }
                .joinToString(" ")
                .lowercase()
            return !isNetworkFailure(error) && listOf(
                "requested format is not available",
                "no suitable formats",
                "no formats found",
                "no video formats found",
                "format is not available",
                "unable to extract",
                "failed to extract",
                "extraction failed",
                "no video could be found",
                "extractor error",
                "error: [",
            ).any(details::contains)
        }
    }
}
