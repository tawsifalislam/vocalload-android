# Vocalload Android — Build Spec for Codespace agent

Build a complete native Android app, debug APK, commit + GitHub release `v1.0-debug` with app-debug.apk.

## App
- Kotlin + Jetpack Compose, Material 3, package `com.vocalload.app`, minSdk 26, targetSdk latest stable.
- Single activity. English UI. Dark theme only.
- Design (unslop direction): quiet/exact/warm; ink-blue neutrals (bg #0E1420, surface #16202F, hairline #FFFFFF14), ONE accent amber #E9A23B; no gradients, no glows, no emoji icons; sentence case; 4px spacing grid; tabular numbers for time; line icons (Material outlined) one stroke feel.
- Signature: waveform line as progress bar — draw the decoded audio waveform (downsampled peaks), fill amber left-to-right with separation progress.

## Features (Phase 1 + 2 in one build)
1. Home screen: logo mark (play triangle + waveform bars, drawn in Compose Canvas, amber on ink squircle), title "Vocalload", tagline "Download video with only vocal".
2. Link input + "Get vocal" button. Link download ON-DEVICE via youtubedl-android (io.github.junkfood02.youtubedl-android:library + ffmpeg) — init YoutubeDL + FFmpeg on first use, download best mp4 <=720p, max 10 min / 50MB free limit with clear errors. Support YouTube/Facebook/Instagram/TikTok/X links.
3. "Upload from gallery" button (ActivityResult PickVisualMedia / OpenDocument for video+audio).
4. Separation: sherpa-onnx Android AAR pinned to 2.0.4, using its C API via JNI. Download and SHA-256 verify the two Spleeter 2-stems INT8 ONNX files from the pinned `csukuangfj/sherpa-onnx-spleeter-2stems-int8` Hugging Face revision (about 50 MiB total) and cache in `filesDir`. Sherpa's Spleeter stem order is vocals at index 0 and accompaniment at index 1. Separate in bounded 512-frame windows with a one-second overlap, one engine per job, and at most eight CPU threads. A one-second silent guard at both ends avoids sherpa's unpadded Spleeter inverse-STFT edge artifact; trim the guards after crossfading.
5. Audio decode: extract audio track to 44.1kHz stereo PCM via MediaCodec/MediaExtractor (or ffmpeg from youtubedl-android). Feed sherpa OfflineSourceSeparation.
6. Results: before/after players (ExoPlayer or MediaPlayer), buttons: Save vocal video (MP4 mux original video + vocal audio via ffmpeg), Save vocal MP3, Share.
7. Save to gallery via MediaStore (Movies/Vocalload, Music/Vocalload). No storage permission needed on API 29+.
8. Free counter: 4 separations/day stored in SharedPreferences with date; when exhausted show Premium screen placeholder (3 plans Starter/Pro/Unlimited, "Coming soon", NO prices).
9. Stages UI: Downloading video / Downloading AI models (first time) / Preparing audio / Removing music (waveform progress based on completed windows, elapsed time, and smoothed ETA only after enough progress) / Ready. Honest error messages, never fake success.
10. Footer: "Developed by Weblow" + "© 2026 Weblow. All rights reserved."

## Quality gates
- `./gradlew assembleDebug` passes, APK installs.
- No hardcoded secrets. No invented prices/stats.
- README with build instructions + architecture notes.
