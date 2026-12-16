package com.vocalload.app

import android.content.ContentValues
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import com.vocalload.app.ui.VocalloadTheme
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val DownloadGlyph = ImageVector.Builder(
    name = "Download",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        moveTo(5f, 20f)
        horizontalLineToRelative(14f)
        verticalLineToRelative(-2f)
        horizontalLineTo(5f)
        close()
        moveTo(19f, 9f)
        horizontalLineToRelative(-4f)
        verticalLineTo(3f)
        horizontalLineTo(9f)
        verticalLineToRelative(6f)
        horizontalLineTo(5f)
        lineToRelative(7f, 7f)
        close()
    }
}.build()

private val PauseGlyph = ImageVector.Builder(
    name = "Pause",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        moveTo(6f, 19f)
        horizontalLineToRelative(4f)
        verticalLineTo(5f)
        horizontalLineTo(6f)
        close()
        moveTo(14f, 5f)
        verticalLineToRelative(14f)
        horizontalLineToRelative(4f)
        verticalLineTo(5f)
        close()
    }
}.build()

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { VocalloadTheme { VocalloadScreen() } }
    }

    @Composable
    private fun VocalloadScreen() {
        val scope = rememberCoroutineScope()
        val initialSnapshot = remember { ProcessingService.snapshot(this@MainActivity) }
        var url by remember { mutableStateOf(initialSnapshot.url.orEmpty()) }
        var selectedUri by remember {
            mutableStateOf(initialSnapshot.sourceUri?.let(Uri::parse))
        }
        var status by remember { mutableStateOf(initialSnapshot.status) }
        var error by remember { mutableStateOf(initialSnapshot.error) }
        var saveMessage by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(initialSnapshot.busy) }
        var progress by remember { mutableFloatStateOf(initialSnapshot.progress) }
        var etaSeconds by remember { mutableStateOf(initialSnapshot.etaSeconds) }
        var screen by remember { mutableStateOf(Screen.Home) }
        var dailyCount by remember { mutableIntStateOf(DailyLimit(this).usedToday()) }
        var resultAudio by remember {
            mutableStateOf(initialSnapshot.outputPath?.let(::File)?.takeIf(File::isFile))
        }
        var beforeAudio by remember {
            mutableStateOf(initialSnapshot.beforePath?.let(::File)?.takeIf(File::isFile))
        }
        var sourceVideo by remember {
            mutableStateOf(initialSnapshot.sourcePath?.let(::File)?.takeIf(File::isFile))
        }
        var waveformPeaks by remember { mutableStateOf<FloatArray?>(null) }
        var selectedIsVideo by remember { mutableStateOf(initialSnapshot.isVideo) }
        var elapsedSeconds by remember { mutableIntStateOf(0) }
        var startedAt by remember { mutableStateOf(initialSnapshot.startedAt) }
        var pendingExport by remember { mutableStateOf<(() -> Unit)?>(null) }

        fun applyProcessingSnapshot(snapshot: ProcessingSnapshot) {
            busy = snapshot.busy
            status = snapshot.status
            progress = snapshot.progress
            etaSeconds = snapshot.etaSeconds
            error = snapshot.error
            startedAt = snapshot.startedAt
            resultAudio = snapshot.outputPath?.let(::File)?.takeIf(File::isFile)
            beforeAudio = snapshot.beforePath?.let(::File)?.takeIf(File::isFile)
            sourceVideo = snapshot.sourcePath?.let(::File)?.takeIf(File::isFile)
            waveformPeaks = snapshot.waveformPeaks
            url = snapshot.url.orEmpty()
            selectedUri = snapshot.sourceUri?.let(Uri::parse)
            selectedIsVideo = snapshot.isVideo
            if (resultAudio != null) dailyCount = DailyLimit(this@MainActivity).usedToday()
        }

        DisposableEffect(this@MainActivity) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    applyProcessingSnapshot(ProcessingService.snapshot(this@MainActivity))
                }
            }
            ContextCompat.registerReceiver(
                this@MainActivity,
                receiver,
                IntentFilter(ProcessingService.ACTION_UPDATE),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            applyProcessingSnapshot(ProcessingService.snapshot(this@MainActivity))
            ProcessingService.resume(this@MainActivity)
            onDispose { unregisterReceiver(receiver) }
        }

        LaunchedEffect(busy, startedAt) {
            if (busy) {
                val started = startedAt.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
                while (isActive) {
                    elapsedSeconds = ((SystemClock.elapsedRealtime() - started) / 1000).toInt()
                    delay(1_000)
                }
            }
        }

        val storagePermission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            val action = pendingExport
            pendingExport = null
            if (granted) action?.invoke()
            else error = "Storage access is needed to save media on Android 9 and earlier."
        }

        fun export(action: () -> Unit) {
            if (
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                pendingExport = action
                storagePermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                action()
            }
        }

        val pickMedia = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri ->
            uri?.let {
                contentResolver.takePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
                selectedUri = it
                selectedIsVideo = contentResolver.getType(it)?.startsWith("video/") == true
                url = ""
                error = null
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Ink,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (screen == Screen.Premium || dailyCount >= 4) {
                    PremiumScreen(onBack = { screen = Screen.Home })
                } else {
                    Header()
                    Spacer(Modifier.height(36.dp))

                    if (status.isNotBlank() && busy) {
                        ProgressCard(
                            status,
                            progress,
                            waveformPeaks,
                            elapsedSeconds,
                            etaSeconds,
                        )
                        Spacer(Modifier.height(24.dp))
                    }

                    if (resultAudio != null && !busy) {
                        ResultCard(
                            audio = resultAudio!!,
                            beforeAudio = beforeAudio,
                            hasVideo = sourceVideo != null,
                            onSaveAudio = {
                                error = null
                                saveMessage = null
                                export {
                                    val vocal = resultAudio!!
                                    scope.launch {
                                        try {
                                            var ffmpegFailure: Exception? = null
                                            val (file, extension) = try {
                                                withContext(Dispatchers.IO) {
                                                    FfmpegTools(this@MainActivity).toMp3(vocal)
                                                } to "mp3"
                                            } catch (e: Exception) {
                                                if (e is CancellationException) throw e
                                                ffmpegFailure = e
                                                vocal to "wav"
                                            }
                                            val path = try {
                                                withContext(Dispatchers.IO) {
                                                    saveAudio(file, extension)
                                                }
                                            } catch (saveError: Exception) {
                                                ffmpegFailure?.let(saveError::addSuppressed)
                                                throw saveError
                                            }
                                            saveMessage = if (extension == "wav") {
                                                "MP3 রূপান্তর হয়নি; WAV সংরক্ষণ করা হয়েছে: $path. " +
                                                    "MP3 conversion failed; saved WAV instead."
                                            } else {
                                                "Saved to $path"
                                            }
                                        } catch (e: Exception) {
                                            error = exceptionMessage(e)
                                        }
                                    }
                                }
                            },
                            onSaveVideo = {
                                error = null
                                saveMessage = null
                                val video = sourceVideo
                                val vocal = resultAudio
                                if (video == null || vocal == null) {
                                    error = "A source video is required to save a vocal video."
                                } else {
                                    export {
                                        scope.launch {
                                            try {
                                                val output = withContext(Dispatchers.IO) {
                                                    try {
                                                        FfmpegTools(this@MainActivity).replaceAudio(video, vocal)
                                                    } catch (e: Exception) {
                                                        if (e is CancellationException) throw e
                                                        try {
                                                            PlatformVideoMuxer(cacheDir).replaceAudio(video, vocal)
                                                        } catch (fallbackError: Exception) {
                                                            fallbackError.addSuppressed(e)
                                                            throw fallbackError
                                                        }
                                                    }
                                                }
                                                val path = withContext(Dispatchers.IO) { saveVideo(output) }
                                                saveMessage = "Saved to $path"
                                            } catch (e: Exception) {
                                                if (e is CancellationException) throw e
                                                val originalUri = selectedUri
                                                var vocalPath: String? = null
                                                var originalVideoPath: String? = null
                                                var saveFailure: Exception? = null
                                                try {
                                                    vocalPath = withContext(Dispatchers.IO) {
                                                        saveAudio(vocal, "wav")
                                                    }
                                                } catch (fallbackError: Exception) {
                                                    if (fallbackError is CancellationException) throw fallbackError
                                                    saveFailure = fallbackError
                                                }
                                                try {
                                                    originalVideoPath = withContext(Dispatchers.IO) {
                                                        saveOriginalVideo(video, originalUri)
                                                    }
                                                } catch (fallbackError: Exception) {
                                                    if (fallbackError is CancellationException) throw fallbackError
                                                    if (saveFailure == null) saveFailure = fallbackError
                                                    else saveFailure?.addSuppressed(fallbackError)
                                                }
                                                if (vocalPath != null && originalVideoPath != null) {
                                                    saveMessage =
                                                        "ভিডিও একত্র করা যায়নি; আলাদা করে সংরক্ষিত: vocal WAV $vocalPath, original video $originalVideoPath. " +
                                                            "Could not combine the tracks; saved the vocal WAV and original video separately."
                                                } else {
                                                    val failure = IllegalStateException(
                                                        "Could not save a vocal video. Please try again.",
                                                        saveFailure,
                                                    )
                                                    failure.addSuppressed(e)
                                                    error = exceptionMessage(failure)
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            onShare = {
                                try {
                                    shareFile(resultAudio!!)
                                } catch (e: Exception) {
                                    error = e.message ?: "Could not share the vocal audio."
                                }
                            },
                            onPreviewError = { error = it },
                        )
                    } else {
                        Text(
                            text = "Remove the music. Keep the voice.",
                            color = WarmWhite,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Processing stays on your device.",
                            color = Muted,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(28.dp))
                        LinkField(value = url, onValueChange = { url = it })
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = {
                                error = null
                                busy = true
                                status = "Downloading video"
                                progress = 0f
                                startedAt = SystemClock.elapsedRealtime()
                                waveformPeaks = null
                                resultAudio = null
                                beforeAudio = null
                                sourceVideo = null
                                selectedUri = null
                                try {
                                    ProcessingService.start(this@MainActivity, url.trim())
                                } catch (e: Exception) {
                                    busy = false
                                    error = NetworkErrors.userMessage(e)
                                }
                            },
                            enabled = !busy && url.isValidSupportedVideoUrl() && dailyCount < 4,
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Amber,
                                contentColor = Ink,
                            ),
                        ) {
                            Icon(DownloadGlyph, contentDescription = null)
                            Text("  Get vocal", fontWeight = FontWeight.SemiBold)
                        }
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = {
                                pickMedia.launch(arrayOf("video/*", "audio/*"))
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null)
                            Text("  Upload from gallery")
                        }
                        if (selectedUri != null) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                "Selected: ${selectedUri?.lastPathSegment ?: "media file"}",
                                color = Muted,
                                fontSize = 12.sp,
                            )
                            Button(
                                onClick = {
                                    val uri = selectedUri ?: return@Button
                                    error = null
                                    busy = true
                                    status = "Downloading AI model"
                                    startedAt = SystemClock.elapsedRealtime()
                                    waveformPeaks = null
                                    resultAudio = null
                                    beforeAudio = null
                                    sourceVideo = null
                                    try {
                                        ProcessingService.start(this@MainActivity, uri, selectedIsVideo)
                                    } catch (e: Exception) {
                                        busy = false
                                        error = NetworkErrors.userMessage(e)
                                    }
                                },
                                enabled = !busy && dailyCount < 4,
                            ) { Text("Get vocal from selected file") }
                        }
                    }

                    error?.let {
                        Spacer(Modifier.height(16.dp))
                        Text(it, color = ErrorRed, fontSize = 13.sp, textAlign = TextAlign.Center)
                    }
                    saveMessage?.let {
                        Spacer(Modifier.height(16.dp))
                        Text(it, color = Amber, fontSize = 13.sp, textAlign = TextAlign.Center)
                    }
                    Spacer(Modifier.weight(1f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Today: $dailyCount / 4", color = Muted, fontSize = 12.sp)
                        TextButton(onClick = { screen = Screen.Premium }) {
                            Text("Premium", color = Amber, fontSize = 12.sp)
                        }
                    }
                    Text(
                        "Developed by Weblow\n© 2026 Weblow. All rights reserved.",
                        color = Muted,
                        fontSize = 11.sp,
                        lineHeight = 17.sp,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }

    private fun exceptionMessage(exception: Exception): String = buildString {
        append(exception.message ?: exception.toString())
        exception.suppressed.forEach {
            append("\n")
            append(it.message ?: it.toString())
        }
    }

    private fun saveAudio(file: File, extension: String): String {
        val mimeType = if (extension == "wav") "audio/wav" else "audio/mpeg"
        return saveMedia(
            file = file,
            collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            name = "Vocalload-vocal.$extension",
            mimeType = mimeType,
            folderType = Environment.DIRECTORY_MUSIC,
        )
    }

    private fun saveVideo(file: File): String =
        saveMedia(
            file = file,
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            name = "Vocalload-vocal.mp4",
            mimeType = "video/mp4",
            folderType = Environment.DIRECTORY_MOVIES,
        )

    private fun saveOriginalVideo(file: File, sourceUri: Uri?): String {
        val mimeTypeMap = MimeTypeMap.getSingleton()
        val uriMimeType = sourceUri?.let(contentResolver::getType)
            ?.takeIf { it.startsWith("video/") }
        val fileMimeType = file.extension.takeIf(String::isNotBlank)
            ?.lowercase()
            ?.let(mimeTypeMap::getMimeTypeFromExtension)
            ?.takeIf { it.startsWith("video/") }
        val mimeType = uriMimeType ?: fileMimeType ?: "video/mp4"
        val extension = mimeTypeMap.getExtensionFromMimeType(mimeType)
            ?: file.extension.takeIf(String::isNotBlank)
            ?: "mp4"
        return saveMedia(
            file = file,
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            name = "Vocalload-original.$extension",
            mimeType = mimeType,
            folderType = Environment.DIRECTORY_MOVIES,
        )
    }

    private fun saveMedia(
        file: File,
        collection: Uri,
        name: String,
        mimeType: String,
        folderType: String,
    ): String {
        require(file.isFile && file.length() > 0L) {
            "The media file to save is missing or empty."
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folderType/Vocalload")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val folder = File(
                Environment.getExternalStoragePublicDirectory(folderType),
                "Vocalload",
            )
            if (!folder.exists() && !folder.mkdirs()) {
                error("Could not create the Vocalload media folder.")
            }
            values.put(MediaStore.MediaColumns.DATA, File(folder, name).absolutePath)
        }
        val uri = contentResolver.insert(collection, values)
            ?: error("Could not create $mimeType in $folderType/Vocalload.")
        try {
            val copiedBytes = contentResolver.openOutputStream(uri, "w")?.use { output ->
                file.inputStream().use { input -> input.copyTo(output) }
            } ?: error("Could not open the saved media file for writing.")
            check(copiedBytes == file.length() && copiedBytes > 0L) {
                "The saved media file is incomplete."
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val published = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                check(contentResolver.update(uri, published, null, null) > 0) {
                    "Could not publish the saved media file."
                }
            }
            val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                arrayOf(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    MediaStore.MediaColumns.SIZE,
                )
            } else {
                arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.SIZE)
            }
            val savedPath = contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst() ||
                    cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)) < file.length()
                ) {
                    null
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val relativePath = cursor.getString(
                        cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH),
                    )
                    val displayName = cursor.getString(
                        cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME),
                    )
                    "$relativePath$displayName"
                } else {
                    cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA))
                }
            } ?: error("The saved media file could not be verified in the gallery.")
            return savedPath
        } catch (e: Exception) {
            try {
                contentResolver.delete(uri, null, null)
            } catch (cleanupError: Exception) {
                e.addSuppressed(cleanupError)
            }
            throw e
        }
    }

    private fun shareFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = when (file.extension.lowercase()) {
                "mp4" -> "video/mp4"
                "wav" -> "audio/wav"
                else -> "audio/mpeg"
            }
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Share vocal audio"))
    }

    private enum class Screen { Home, Premium }
}

@Composable
private fun Header() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(SurfaceBlue),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(34.dp)) {
                val centerY = size.height / 2
                val path = Path().apply {
                    moveTo(size.width * 0.1f, size.height * 0.28f)
                    lineTo(size.width * 0.1f, size.height * 0.72f)
                    lineTo(size.width * 0.42f, centerY)
                    close()
                }
                drawPath(path, Amber)
                for ((i, h) in listOf(.28f, .5f, .74f, .42f, .62f).withIndex()) {
                    val x = size.width * (.55f + i * .085f)
                    drawLine(
                        Amber,
                        androidx.compose.ui.geometry.Offset(x, centerY - size.height * h / 2),
                        androidx.compose.ui.geometry.Offset(x, centerY + size.height * h / 2),
                        strokeWidth = 2.dp.toPx(),
                    )
                }
            }
        }
        Spacer(Modifier.size(12.dp))
        Column {
            Text("Vocalload", color = WarmWhite, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Text("Download video with only vocal", color = Muted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun LinkField(value: String, onValueChange: (String) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceBlue)
            .border(1.dp, Hairline, RoundedCornerShape(14.dp))
            .padding(16.dp),
    ) {
        Text("Video link", color = Muted, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = WarmWhite),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) Text("Paste a link", color = Muted)
                    inner()
                }
            },
        )
    }
}

@Composable
private fun ProgressCard(
    stage: String,
    progress: Float,
    waveformPeaks: FloatArray?,
    elapsedSeconds: Int,
    etaSeconds: Long?,
) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(SurfaceBlue).padding(18.dp),
    ) {
        Text(stage, color = WarmWhite, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(16.dp))
        WaveformProgress(progress, waveformPeaks)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                "${(progress * 100).toInt()}% · ${formatDuration(elapsedSeconds.toLong())} elapsed",
                color = Muted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
            etaSeconds?.let {
                Text(
                    "ETA ${formatDuration(it)}",
                    color = Muted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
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

@Composable
private fun WaveformProgress(progress: Float, waveformPeaks: FloatArray?) {
    Canvas(Modifier.fillMaxWidth().height(36.dp)) {
        val bars = waveformPeaks?.size ?: 1
        val gap = size.width / (bars * 1.65f)
        val barWidth = gap * .65f
        for (index in 0 until bars) {
            val amplitude = waveformPeaks?.get(index) ?: 0.02f
            val height = size.height * amplitude.coerceAtLeast(.02f)
            val x = index * (barWidth + gap)
            drawLine(
                color = if (index.toFloat() / bars < progress) Amber else Muted.copy(alpha = .38f),
                start = androidx.compose.ui.geometry.Offset(x, (size.height - height) / 2),
                end = androidx.compose.ui.geometry.Offset(x, (size.height + height) / 2),
                strokeWidth = barWidth,
            )
        }
    }
}

@Composable
private fun ResultCard(
    audio: File,
    beforeAudio: File?,
    hasVideo: Boolean,
    onSaveAudio: () -> Unit,
    onSaveVideo: () -> Unit,
    onShare: () -> Unit,
    onPreviewError: (String) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .background(SurfaceBlue).padding(20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = Amber)
            Text("  Vocal is ready", color = WarmWhite, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(20.dp))
        beforeAudio?.let { AudioPreview("Before", it, onPreviewError) }
        Spacer(Modifier.height(12.dp))
        AudioPreview("After", audio, onPreviewError)
        Spacer(Modifier.height(20.dp))
        Button(onClick = onSaveAudio, modifier = Modifier.fillMaxWidth()) {
            Text("Save vocal MP3")
        }
        OutlinedButton(
            onClick = onSaveVideo,
            enabled = hasVideo,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Save vocal video")
        }
        TextButton(onClick = onShare, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.Share, contentDescription = null)
            Text("  Share")
        }
    }
}

@Composable
private fun AudioPreview(label: String, file: File, onError: (String) -> Unit) {
    val context = LocalContext.current
    val player = remember(file) { MediaPlayer() }
    var prepared by remember(file) { mutableStateOf(false) }
    var playing by remember(file) { mutableStateOf(false) }

    DisposableEffect(player) {
        player.setOnPreparedListener { prepared = true }
        player.setOnCompletionListener { playing = false }
        onDispose { player.release() }
    }
    androidx.compose.runtime.LaunchedEffect(file) {
        try {
            player.setDataSource(context, Uri.fromFile(file))
            player.prepareAsync()
        } catch (e: Exception) {
            prepared = false
            onError(e.message ?: "Could not open $label audio for playback.")
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Muted, fontSize = 12.sp)
        Spacer(Modifier.weight(1f))
        Text(file.name, color = WarmWhite, fontSize = 12.sp)
        IconButton(
            onClick = {
                if (playing) {
                    player.pause()
                    playing = false
                } else {
                    player.start()
                    playing = true
                }
            },
            enabled = prepared,
        ) {
            Icon(
                if (playing) PauseGlyph else Icons.Filled.PlayArrow,
                contentDescription = if (playing) "Pause $label audio" else "Play $label audio",
                tint = Amber,
            )
        }
    }
}

@Composable
private fun PremiumScreen(onBack: () -> Unit) {
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TextButton(onClick = onBack, modifier = Modifier.align(Alignment.Start)) {
            Text("Back", color = Amber)
        }
        Spacer(Modifier.height(32.dp))
        Text("Premium", color = WarmWhite, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Text("More room for your work.", color = Muted, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(32.dp))
        listOf("Starter", "Pro", "Unlimited").forEach { plan ->
            Column(
                Modifier.fillMaxWidth().padding(bottom = 12.dp).clip(RoundedCornerShape(16.dp))
                    .background(SurfaceBlue).padding(20.dp),
            ) {
                Text(plan, color = WarmWhite, fontWeight = FontWeight.SemiBold)
                Text("Coming soon", color = Amber, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

private val Ink = Color(0xFF0E1420)
private val SurfaceBlue = Color(0xFF16202F)
private val Hairline = Color(0x24FFFFFF)
private val Amber = Color(0xFFE9A23B)
private val WarmWhite = Color(0xFFF2F1EE)
private val Muted = Color(0xFF9AA5B4)
private val ErrorRed = Color(0xFFFF8B80)

internal fun String.isValidSupportedVideoUrl(): Boolean {
    val uri = Uri.parse(trim())
    if (!uri.scheme.equals("https", ignoreCase = true) &&
        !uri.scheme.equals("http", ignoreCase = true)
    ) return false
    val host = uri.host?.lowercase() ?: return false
    return listOf(
        "youtube.com", "youtu.be", "facebook.com", "fb.watch", "instagram.com",
        "instagr.am", "threads.net", "threads.com", "tiktok.com", "twitter.com", "x.com",
    ).any { host == it || host.endsWith(".$it") }
}
