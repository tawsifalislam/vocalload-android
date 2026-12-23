package com.vocalload.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

data class ProcessingSnapshot(
    val busy: Boolean,
    val status: String,
    val progress: Float,
    val etaSeconds: Long?,
    val startedAt: Long,
    val error: String?,
    val outputPath: String?,
    val beforePath: String?,
    val sourcePath: String?,
    val waveformPeaks: FloatArray?,
    val url: String?,
    val sourceUri: String?,
    val isVideo: Boolean,
)

class ProcessingService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var jobRunning = false
    @Volatile private var cancelRequested = false
    @Volatile private var activeProcessor: AudioProcessor? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelRequested = true
            activeProcessor?.cancelSeparation()
            preferences().edit().putBoolean(KEY_BUSY, false).putString(KEY_STATUS, "")
                .putFloat(KEY_PROGRESS, 0f).putString(KEY_ERROR, null)
                .putString(KEY_OUTPUT, null).apply()
            sendBroadcast(Intent(ACTION_UPDATE).setPackage(packageName))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        cancelRequested = false
        createNotificationChannel()
        startForegroundCompat(notification("Preparing", 0f))
        if (intent?.action == ACTION_START) {
            val url = intent.getStringExtra(EXTRA_URL)
            val sourceUri = intent.getStringExtra(EXTRA_URI)
            val isVideo = intent.getBooleanExtra(EXTRA_IS_VIDEO, false)
            val qualityMode = if (intent.hasExtra(EXTRA_MODE)) {
                QualityMode.entries.firstOrNull { it.nativeMode == intent.getIntExtra(EXTRA_MODE, 0) } ?: QualityMode.FAST
            } else if (intent.getBooleanExtra("high_mode", false)) QualityMode.HIGH else QualityMode.FAST
            if (url.isNullOrBlank() && sourceUri.isNullOrBlank()) {
                finishWithError(IllegalArgumentException("Choose a video link or media file."))
                return START_NOT_STICKY
            }
            val prefs = preferences()
            prefs.edit()
                .putString(KEY_URL, url)
                .putString(KEY_URI, sourceUri)
                .putBoolean(KEY_IS_VIDEO, isVideo)
                .putInt(KEY_MODE, qualityMode.nativeMode)
                .putLong(KEY_STARTED_AT, SystemClock.elapsedRealtime())
                .putLong(KEY_ETA_SECONDS, NO_ETA)
                .putBoolean(KEY_BUSY, true)
                .putString(KEY_ERROR, null)
                .putString(KEY_OUTPUT, null)
                .putString(KEY_BEFORE, null)
                .putString(KEY_SOURCE, null)
                .putString(KEY_WAVEFORM, null)
                .apply()
        }
        if (preferences().getBoolean(KEY_BUSY, false)) {
            startWork()
        } else if (intent?.action != ACTION_START) {
            // Resume/redelivered intent after the job already finished:
            // do not stay in the foreground forever with a stale notice.
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_REDELIVER_INTENT
    }

    private fun startWork() {
        if (jobRunning) return
        jobRunning = true
        executor.execute {
            try {
                // Hold the CPU for download/model fetch too, not only
                // separation, so a screen-off download does not stall.
                acquireWakeLock()
                val prefs = preferences()
                val url = prefs.getString(KEY_URL, null)
                val uriValue = prefs.getString(KEY_URI, null)
                val isVideo = prefs.getBoolean(KEY_IS_VIDEO, false)
                val source = if (!url.isNullOrBlank()) {
                    update("Downloading video", 0f)
                    VideoDownloader(this).download(url) { update("Downloading video", it) }
                } else {
                    val uri = Uri.parse(uriValue ?: error("The selected media is unavailable."))
                    update("Preparing media", 0f)
                    copyToCache(uri)
                }
                preferences().edit().putString(KEY_SOURCE, source.absolutePath).apply()
                if (cancelRequested) throw java.util.concurrent.CancellationException("Cancelled")
                processMedia(source, isVideo || !url.isNullOrBlank(), prefs.getInt(KEY_MODE, -1).let { saved ->
                    if (saved >= 0) QualityMode.entries.firstOrNull { it.nativeMode == saved } ?: QualityMode.FAST
                    else if (prefs.getBoolean("high_mode", false)) QualityMode.HIGH else QualityMode.FAST
                })
                update("Ready", 1f, busy = false)
                preferences().edit().putString(KEY_ERROR, null).apply()
                stopSelf()
            } catch (e: Exception) {
                if (cancelRequested) {
                    preferences().edit().putBoolean(KEY_BUSY, false).putString(KEY_STATUS, "")
                        .putString(KEY_ERROR, null).putString(KEY_OUTPUT, null).apply()
                    sendBroadcast(Intent(ACTION_UPDATE).setPackage(packageName))
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    Log.e(TAG, "Media processing failed.", e)
                    finishWithError(e)
                }
            } finally {
                releaseWakeLock()
                jobRunning = false
            }
        }
    }

    private fun copyToCache(uri: Uri): File {
        val directory = File(cacheDir, "imports").apply { mkdirs() }
        val file = File(directory, "${UUID.randomUUID()}.media")
        contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        } ?: error("Could not read the selected media file.")
        return file
    }

    private fun processMedia(source: File, isVideo: Boolean, qualityMode: QualityMode = QualityMode.FAST) {
        val modelCache = ModelCache(this)
        val needsModelDownload = !modelCache.isCached(qualityMode.needsSpleeter)
        val downloadStage = modelCache.downloadStage(qualityMode.needsSpleeter)
        if (needsModelDownload) update(downloadStage, 0f)
        val model = modelCache.ensureAvailable(qualityMode.needsSpleeter) {
            if (needsModelDownload) update(downloadStage, it)
        }

        update("Preparing audio", 0f)
        acquireWakeLock()
        val processor = AudioProcessor().also { activeProcessor = it }
        // v2.4: streaming decode + 2-minute chunked separation, so
        // 20-minute videos fit in C11 memory.
        val raw = File(cacheDir, "decoded.raw")
        val decoded = processor.decodeToRawFile(source, raw)
        preferences().edit()
            .putString(KEY_WAVEFORM, decoded.waveformPeaks.joinToString(","))
            .apply()
        sendBroadcast(Intent(ACTION_UPDATE).setPackage(packageName))
        update("Removing music (${qualityMode.label})", 0f)
        val output = File(cacheDir, "vocals.wav")
        val before = File(cacheDir, "before.wav")
        try {
            processor.separateChunked(model, raw, decoded.frameCount, output, before, qualityMode) { progress, etaSeconds ->
                update("Removing music (${qualityMode.label})", progress, etaSeconds = etaSeconds)
            }
        } finally {
            raw.delete()
        }

        DailyLimit(this).recordSuccess()
        preferences().edit()
            .putString(KEY_OUTPUT, output.absolutePath)
            .putString(KEY_BEFORE, before.absolutePath)
            .putString(KEY_SOURCE, if (isVideo) source.absolutePath else null)
            .apply()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val manager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:processing")
            .apply { acquire(WAKE_LOCK_TIMEOUT_MS) }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun update(
        stage: String,
        progress: Float,
        busy: Boolean = true,
        etaSeconds: Long? = null,
    ) {
        val safeProgress = progress.coerceIn(0f, 1f)
        preferences().edit()
            .putBoolean(KEY_BUSY, busy)
            .putString(KEY_STATUS, stage)
            .putFloat(KEY_PROGRESS, safeProgress)
            .putLong(KEY_ETA_SECONDS, etaSeconds ?: NO_ETA)
            .apply()
        val notificationText = etaSeconds?.let { "$stage · ETA ${formatDuration(it)}" } ?: stage
        val notification = notification(notificationText, safeProgress)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, notification)
        sendBroadcast(Intent(ACTION_UPDATE).setPackage(packageName))
    }

    private fun finishWithError(error: Throwable) {
        val userMessage = NetworkErrors.userMessage(error)
        preferences().edit()
            .putBoolean(KEY_BUSY, false)
            .putString(KEY_STATUS, "Could not finish")
            .putFloat(KEY_PROGRESS, 0f)
            .putLong(KEY_ETA_SECONDS, NO_ETA)
            .putString(KEY_ERROR, userMessage)
            .apply()
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification(userMessage, 0f, ongoing = false))
        sendBroadcast(Intent(ACTION_UPDATE).setPackage(packageName))
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun notification(
        text: String,
        progress: Float,
        ongoing: Boolean = true,
    ): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Vocalload")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setProgress(100, (progress * 100).toInt(), false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Download and processing",
                NotificationManager.IMPORTANCE_LOW,
            )
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun preferences() = getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    override fun onDestroy() {
        executor.shutdownNow()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val ACTION_UPDATE = "com.vocalload.app.PROCESSING_UPDATE"
        const val ACTION_START = "com.vocalload.app.PROCESSING_START"
        const val ACTION_RESUME = "com.vocalload.app.PROCESSING_RESUME"
        const val ACTION_CANCEL = "com.vocalload.app.PROCESSING_CANCEL"
        const val EXTRA_URL = "url"
        const val EXTRA_URI = "uri"
        const val EXTRA_IS_VIDEO = "is_video"
        const val EXTRA_MODE = "quality_mode"


        private const val TAG = "ProcessingService"
        private const val PREFERENCES = "processing"
        private const val CHANNEL_ID = "processing"
        private const val NOTIFICATION_ID = 101
        private const val WAKE_LOCK_TIMEOUT_MS = 4L * 60 * 60 * 1000
        private const val KEY_BUSY = "busy"
        private const val KEY_STATUS = "status"
        private const val KEY_PROGRESS = "progress"
        private const val KEY_ETA_SECONDS = "eta_seconds"
        private const val KEY_STARTED_AT = "started_at"
        private const val KEY_ERROR = "error"
        private const val KEY_OUTPUT = "output"
        private const val KEY_BEFORE = "before"
        private const val KEY_SOURCE = "source"
        private const val KEY_URL = "url"
        private const val KEY_URI = "uri"
        private const val KEY_IS_VIDEO = "is_video"
        private const val KEY_MODE = "quality_mode"
        private const val KEY_WAVEFORM = "waveform"
        private const val NO_ETA = -1L

        fun start(context: Context, url: String, qualityMode: QualityMode = QualityMode.FAST) {
            val intent = Intent(context, ProcessingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_MODE, qualityMode.nativeMode)
            ContextCompat.startForegroundService(context, intent)
        }

        fun start(context: Context, uri: Uri, isVideo: Boolean, qualityMode: QualityMode = QualityMode.FAST) {
            val intent = Intent(context, ProcessingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_URI, uri.toString())
                .putExtra(EXTRA_IS_VIDEO, isVideo)
                .putExtra(EXTRA_MODE, qualityMode.nativeMode)
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            context.startService(
                Intent(context, ProcessingService::class.java).setAction(ACTION_CANCEL),
            )
        }

        fun resume(context: Context) {
            if (!snapshot(context).busy) return
            ContextCompat.startForegroundService(
                context,
                Intent(context, ProcessingService::class.java).setAction(ACTION_RESUME),
            )
        }

        fun snapshot(context: Context): ProcessingSnapshot {
            val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            return ProcessingSnapshot(
                busy = prefs.getBoolean(KEY_BUSY, false),
                status = prefs.getString(KEY_STATUS, "").orEmpty(),
                progress = prefs.getFloat(KEY_PROGRESS, 0f),
                etaSeconds = prefs.getLong(KEY_ETA_SECONDS, NO_ETA).takeIf { it >= 0L },
                startedAt = prefs.getLong(KEY_STARTED_AT, 0L),
                error = prefs.getString(KEY_ERROR, null),
                outputPath = prefs.getString(KEY_OUTPUT, null),
                beforePath = prefs.getString(KEY_BEFORE, null),
                sourcePath = prefs.getString(KEY_SOURCE, null),
                waveformPeaks = prefs.getString(KEY_WAVEFORM, null)
                    ?.split(",")
                    ?.mapNotNull(String::toFloatOrNull)
                    ?.toFloatArray(),
                url = prefs.getString(KEY_URL, null),
                sourceUri = prefs.getString(KEY_URI, null),
                isVideo = prefs.getBoolean(KEY_IS_VIDEO, false),
            )
        }
    }

    private fun formatDuration(seconds: Long): String {
        val hours = seconds / 3_600
        val minutes = (seconds % 3_600) / 60
        val remainder = seconds % 60
        return if (hours > 0L) {
            "%d:%02d:%02d".format(hours, minutes, remainder)
        } else {
            "%02d:%02d".format(minutes, remainder)
        }
    }
}
