# Vocalload for Android

Vocalload is a Kotlin/Jetpack Compose Android client for selecting video or audio, downloading supported public YouTube, Facebook, Instagram, Threads, TikTok, and X links on-device, and saving vocal-only output to the media library.

## Build

Use JDK 17 and Android SDK platform 36:

```sh
./gradlew assembleDebug
```

The Gradle build downloads the pinned sherpa-onnx 2.0.4 Android AAR from its upstream GitHub release and verifies its SHA-256 digest. A small JNI bridge calls sherpa-onnx's exported source-separation C API because the AAR does not expose a Kotlin wrapper. yt-dlp and FFmpeg are supplied by the pinned youtubedl-android 0.18.1 artifacts. Two SHA-256-verified Spleeter 2-stems INT8 ONNX files are downloaded on first processing (about 50 MiB total) and cached in the app's private files directory.

## Architecture

- `MainActivity` owns the Compose home, progress, result, and premium placeholder screens.
- `ProcessingService` keeps link downloads and separation in a foreground service, persists progress/results for returning to the app, and holds a partial wake lock while decoding and separating audio.
- `VideoDownloader` runs yt-dlp on-device with network retries and a 480p link-download cap, and enforces the free download size and duration caps.
- `ModelCache` downloads and verifies both Spleeter model files and removes the obsolete UVR cache. `AudioProcessor` decodes/resamples audio, extracts waveform peaks, calls the JNI bridge, and writes vocal WAV output. Audio is separated in overlapping, bounded 512-frame windows with one loaded engine per job; progress is based on completed windows and ETA appears only after enough measured progress.
- Android's document picker and `MediaStore` are used for media import/export; no broad storage permission is requested.
