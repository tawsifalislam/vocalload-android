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
        updateYtDlpOnce()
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

    private fun updateYtDlpOnce() {
        if (ytDlpUpdateAttempted) return
        ytDlpUpdateAttempted = true
        try {
            // v2.5: bundled yt-dlp goes stale fast; YouTube now needs
            // visionos/android_vr clients. Update binary once per process.
            val status = YoutubeDL.getInstance()
                .updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
            Log.i(TAG, "yt-dlp update: $status")
        } catch (e: Exception) {
            Log.w(TAG, "yt-dlp update failed; using bundled binary.", e)
        }
    }

    private fun downloadOnce(uri: Uri, originalUri: Uri, onProgress: (Float) -> Unit): File {
        val workDirectory = File(outputDirectory, UUID.randomUUID().toString()).apply { mkdirs() }
        val normalized = uri.toString()
        val outputTemplate = File(workDirectory, "%(id)s.%(ext)s").absolutePath
        fun request(format: String?, applyLimits: Boolean) = YoutubeDLRequest(normalized).apply {
            addOption("--no-playlist")
            if (applyLimits) {
                // "<=?" lets videos with unknown duration metadata pass;
                // the real duration is checked on the downloaded file.
                addOption("--match-filter", "duration <=? 1200")
                addOption("--max-filesize", "200M")
            }
            addOption("--no-warnings")
            addOption("--merge-output-format", "mp4")
            addOption("--retries", "10")
            addOption("-N", "4")  // v2.4 concurrent fragments
            addOption("--fragment-retries", "10")
            addOption("--socket-timeout", "30")
            addOption("--extractor-retries", "3")
            if (platformName(originalUri.host.orEmpty().lowercase()) == "YouTube") {
                addOption("--extractor-args",
                    "youtube:player_client=visionos,android_vr,web_safari,tv,default")
            }
            if (format != null) addOption("-f", format)
            addOption("-o", outputTemplate)
        }
        // v2.0: one shared fallback chain for YouTube, Facebook, Instagram,
        // TikTok, X and Threads. Prefer a single progressive MP4 (<=480p
        // first), then progressively broader selectors, plain "best", and
        // finally no selector at all (also without the duration/filesize
        // pre-filters, whose metadata can be wrong; the real 200 MB / 20 min
        // limits are still enforced on the downloaded file below). No
        // platform-specific selector may hard-fail the download: every
        // non-network failure moves on to the next attempt.
        val attempts: List<Pair<String?, Boolean>> = listOf(
            // v2.5: YouTube has no progressive formats anymore; merged
            // DASH 480p first is fastest and matches visionos client.
            // v3.3: H.264/H.265 ONLY. The old mp4/any-codec fallbacks
            // picked AV1 (video/av01) which the C11 cannot mux/decode,
            // so Save vocal video failed after separation.
            ("bestvideo[height<=480][vcodec^=avc]+bestaudio[ext=m4a]/" +
                "bestvideo[height<=480][vcodec^=hev]+bestaudio[ext=m4a]/" +
                "bestvideo[height<=480][vcodec^=hvc]+bestaudio[ext=m4a]/" +
                "bestvideo[height<=360][vcodec^=avc]+bestaudio[ext=m4a]/" +
                "bestvideo[vcodec^=avc]+bestaudio[ext=m4a]/" +
                "bestvideo[height<=720][vcodec^=h264]+bestaudio") to true,
            PREFERRED_PROGRESSIVE_MP4_FORMAT to true,
            // v2.1: merged DASH (the v1.4 Facebook path). Facebook and
            // some YouTube videos expose only separate video/audio
            // streams, so progressive-only selectors can never match.
            ("bestvideo[height<=720][vcodec^=avc]+bestaudio[ext=m4a]/" +
                "bestvideo[height<=720][vcodec^=hev]+bestaudio[ext=m4a]/" +
                "bestvideo[height<=720][vcodec^=hvc]+bestaudio[ext=m4a]") to true,
            ("best[ext=mp4][vcodec^=avc1][acodec!=none]/" +
                "best[ext=mp4][vcodec^=hev1][acodec!=none]/" +
                "best[ext=mp4][vcodec^=hvc1][acodec!=none]") to true,
            "best[vcodec^=avc][acodec!=none][height<=720]/best[vcodec^=avc][acodec!=none]" to true,
            "best[vcodec^=hev][acodec!=none]/best[vcodec^=hvc][acodec!=none]" to true,
        )
        for ((index, attempt) in attempts.withIndex()) {
            val (format, applyLimits) = attempt
            try {
                YoutubeDL.getInstance().execute(request(format, applyLimits)) { percent, _, _ ->
                    onProgress((percent / 100f).coerceIn(0f, 1f))
                }
                val downloaded = workDirectory.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") && it.length() > 0 }
                    ?.maxByOrNull(File::lastModified)
                    ?: throw IllegalStateException(
                        "The download finished without producing a video file.",
                    )
                validateDownloadedVideo(downloaded)
                if (downloaded.length() > MAX_DOWNLOAD_BYTES) {
                    throw IllegalArgumentException(
                        "This video is over the 200 MB download limit.",
                    )
                }
                val durationMs = MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(downloaded.absolutePath)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()
                } ?: throw IllegalArgumentException(
                    "Could not read the downloaded video's duration.",
                )
                if (durationMs > MAX_DURATION_MS) {
                    throw IllegalArgumentException(
                        "This video is longer than the 10-minute free limit.",
                    )
                }
                Log.i(
                    TAG,
                    "Downloaded ${originalUri.host} with format " +
                        "${format ?: "<none>"} (attempt ${index + 1}/${attempts.size})",
                )
                return downloaded
            } catch (failure: Exception) {
                workDirectory.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
                if (NetworkErrors.isNetworkFailure(failure)) {
                    workDirectory.deleteRecursively()
                    throw failure
                }
                limitFailureMessage(failure)?.let { message ->
                    workDirectory.deleteRecursively()
                    throw IllegalArgumentException(message, failure)
                }
                if (failure is IllegalArgumentException &&
                    (failure.message?.contains("200 MB") == true ||
                        failure.message?.contains("10-minute") == true)
                ) {
                    workDirectory.deleteRecursively()
                    throw failure
                }
                if (index == attempts.lastIndex) {
                    workDirectory.deleteRecursively()
                    throw friendlyExtractionFailure(failure, originalUri)
                }
                Log.w(
                    TAG,
                    "Download attempt ${index + 1}/${attempts.size} " +
                        "(format=${format ?: "<none>"}) failed for ${originalUri.host}; " +
                        "trying a broader fallback.",
                    failure,
                )
            }
        }
        workDirectory.deleteRecursively()
        throw IllegalStateException("The download could not be completed.")
    }

    private fun validateDownloadedVideo(file: File) {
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
                "The downloaded file must contain video and audio tracks."
            }
            require(videoMimes.any { it == "video/avc" || it == "video/hevc" }) {
                "The downloaded file uses an unsupported video codec: ${videoMimes.joinToString()}."
            }
        } finally {
            extractor.release()
        }
    }

    private companion object {
        const val TAG = "VideoDownloader"
        @Volatile var ytDlpUpdateAttempted = false
        const val DOWNLOAD_ATTEMPTS = 3
        const val RETRY_BACKOFF_MS = 750L
        const val MAX_DOWNLOAD_BYTES = 200L * 1024 * 1024
        const val MAX_DURATION_MS = 20L * 60 * 1000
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
            val platform = platformName(host) ?: return stripTrackingParameters(uri)
            val path = uri.path.orEmpty().lowercase()
            val needsResolution = host == "fb.watch" || host == "vm.tiktok.com" ||
                host == "vt.tiktok.com" || host == "instagr.am" ||
                path.contains("/share/")
            if (!needsResolution) return stripTrackingParameters(uri)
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
                        throw IllegalStateException(
                            "$platform link resolution returned HTTP $responseCode.",
                        )
                    }
                    val resolved = Uri.parse(connection.url.toString())
                    val resolvedPath = resolved.path.orEmpty().lowercase()
                    val resolvedPlatform = platformName(resolved.host.orEmpty().lowercase())
                    if (resolvedPlatform == platform &&
                        !resolvedPath.contains("/login") &&
                        !resolvedPath.contains("checkpoint") &&
                        !resolvedPath.contains("/accounts/login")
                    ) {
                        stripTrackingParameters(resolved)
                    } else {
                        // A share link that resolves to a login wall must not
                        // replace the original link yt-dlp might handle.
                        Log.w(TAG, "$platform share link resolved to $resolved; using original.")
                        stripTrackingParameters(uri)
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not resolve $platform share URL; using the original link.", e)
                stripTrackingParameters(uri)
            }
        }

        private val TRACKING_PARAMETERS = setOf(
            "rdid", "share_url", "fbclid", "igsh", "igshid", "mibextid",
            "_r", "_t", "si", "feature", "s",
        )

        fun stripTrackingParameters(uri: Uri): Uri {
            val builder = uri.buildUpon().clearQuery()
            uri.queryParameterNames
                .filterNot { it.lowercase() in TRACKING_PARAMETERS }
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

        fun friendlyExtractionFailure(error: Exception, uri: Uri): Exception {
            val platform = platformName(uri.host.orEmpty().lowercase()) ?: "This platform"
            val message = if (requiresLogin(error)) {
                "$platform blocked this video behind a login wall. Try a public link, " +
                    "or upload the video file instead."
            } else {
                "ভিডিওটি ডাউনলোড করা যাচ্ছে না। ভিডিও ফাইলটি আপলোড করে চেষ্টা করুন। " +
                    "Unable to download this $platform video; please upload the video file instead."
            }
            return IllegalStateException(message, error)
        }

        fun isLimitFailure(details: String): Boolean =
            listOf(
                "max-filesize",
                "larger than max",
                "file is larger than",
                "exceeds the maximum file size",
            ).any(details::contains)

        fun limitFailureMessage(error: Throwable): String? {
            val details = errorDetails(error)
            // Only a real filesize abort is final. A bare "duration" mention
            // (e.g. the match-filter message) must not abort the fallback
            // chain: the final no-selector attempt drops the pre-filters and
            // the downloaded file's real duration is checked afterwards.
            return if (isLimitFailure(details)) {
                "This video is over the 200 MB download limit."
            } else {
                null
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
                host.equals("fb.watch", ignoreCase = true) ||
                host.equals("fb.com", ignoreCase = true) ||
                host.endsWith(".fb.com", ignoreCase = true) -> "Facebook"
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
        "socket timeout",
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
