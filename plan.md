# Vocalload Android APK — Plan (2026-12-14)

Why: web version crashes on user's phone (Chrome Aw, Snap / bad_alloc) — browser WASM memory too limited. Native app solves memory + link download (phone's own IP, no datacenter block).

## Stack
- Kotlin + Jetpack Compose (like Hisab), package com.vocalload.app
- Separation: sherpa-onnx 2.0.4 Android AAR (native CPU) with the verified Spleeter 2-stems INT8 vocals and accompaniment models (~50 MiB total), downloaded from Hugging Face on first use and cached outside the APK. Process in bounded, overlapping windows and keep one model engine alive per job.
- Link download on-device: youtubedl-android (yt-dlp + ffmpeg bundled) for YouTube/Facebook/Instagram/TikTok/X using phone IP.
- Upload from gallery (video/audio picker), save vocal-only MP4/MP3 to gallery (MediaStore).
- Free: 4 videos/day counter (local), Premium placeholder (3 plans, prices TBD — do not invent).
- UI: English, dark navy like web, play+wave logo, stages with progress (Downloading -> Removing music -> Ready).
- Branding: "Developed by Weblow" footer.

## Build route (VM cannot build Android)
- GitHub repo tawsifalislam/vocalload-android (public or private — user to confirm; default private)
- Build via GitHub Codespaces + Copilot CLI (same route as Hisab), debug APK release on GitHub.
- User installs APK over phone; test: 16s video upload + Facebook link.

## Phases
1. Skeleton: UI + gallery upload + sherpa separation + save MP3/MP4. (core value)
2. Link download via youtubedl-android.
3. Free counter + Premium screen + polish.

## Design direction (unslop, 2026-12-14)
- Product: removes instrumental music from a video, leaving only the voice, for people who repost nasheed/lecture clips.
- Character: quiet, exact, a little warm.
- World: a small recording room at night — dark ink-blue surfaces, one warm amber signal light, waveform lines.
- Moments: the live waveform during processing (real audio shape, amber on ink), and the before/after player pair.
- Signature: a single horizontal waveform line that is the progress bar — it fills with amber as separation proceeds.
Rules: one accent (amber), tinted ink neutrals, no gradients/glows/emoji icons, sentence case, 4px spacing grid, tabular numbers for time, line icons one stroke.
