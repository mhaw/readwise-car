# Readwise Car (Android Auto)

Personal Android Auto audio player for Readwise Reader articles using local **Kokoro-82M Neural TTS** (via Sherpa-ONNX `v1.13.8`, 100% offline on-device) with automatic Android System TTS fallback, Jetpack Media3 (`1.11.1`), ExoPlayer, and Room offline caching.

## Highlights
- **Local Open-Weight Neural Voice (Kokoro-82M int8)**: Download once (~98 MB) inside the phone companion app on Wi-Fi, choose from 11 US & UK English voices, and synthesize 100% offline.
- **Car Controls**: Main Android Auto controls for **Rewind 15s**, **Forward 30s** (seamlessly crosses section boundaries), always-visible **Speed** (`0.8x–2.0x`), **Archive**, and **Next Article** (overflow).
- **Exact Resume**: Saves chunk + millisecond position and supports Android Auto Playback Resumption.

## Configuration
- **Package ID**: `io.github.mhaw.readwisecar`
- **Default Playback Speed**: `1x`
- **Offline HTML Pre-Cache**: `12` articles per sync
- **Auto-Advance**: `Enabled`

## Build Path 1: Cloud APK via GitHub Actions (No Android Studio)
1. Push this folder to a private GitHub repository.
2. Open the **Actions** tab and wait ~3 minutes for `Build Readwise Car Debug APK` to finish (it automatically fetches `sherpa-onnx-1.13.8.aar`).
3. Download `readwise-car-debug-apk`, unzip, and install `app-debug.apk` on your Android phone (or via `adb install -r --user 0 app-debug.apk`).

## Build Path 2: Android Studio
1. Download the Sherpa-ONNX AAR into `app/libs/` before opening in Android Studio:
   ```bash
   mkdir -p app/libs && curl -fSL -o app/libs/sherpa-onnx-1.13.8.aar https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-1.13.8.aar
   ```
2. Open this folder directly in Android Studio, connect your phone with USB Debugging enabled, and click **Run**.

## Unlocking Sideloaded Apps in Android Auto
1. On your phone, open **Settings -> Android Auto**.
2. Tap **Version** 10 times to enable Developer Settings.
3. Tap the 3-dot menu -> **Developer settings** -> enable **Unknown sources**.
4. Open **Readwise Car**, paste your token from `https://readwise.io/access_token`, tap **Sync Now**, and optionally download the **Kokoro-82M Neural** voice model on Wi-Fi.
