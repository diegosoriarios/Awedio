<p align="center"><img src="icon.webp" width="128" alt="Awedio icon"></p>

# awedio

[![Release](https://img.shields.io/github/v/release/diegosoriarios/Awedio?label=release&logo=github)](https://github.com/diegosoriarios/Awedio/releases)
[![Min API](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?logo=android&logoColor=white)](https://developer.android.com/about/versions/oreo)
[![Powered by whisper.cpp](https://img.shields.io/badge/powered%20by-whisper.cpp-blueviolet)](https://github.com/ggml-org/whisper.cpp)
[![Powered by tinyasr](https://img.shields.io/badge/powered%20by-tinyasr-blue)](https://github.com/dkaraush/tinyasr)

Offline, on-device **speech-to-text for Android** powered by [whisper.cpp](https://github.com/ggml-org/whisper.cpp) and [tinyasr](https://github.com/dkaraush/tinyasr).
No accounts, no cloud, no telemetry — your audio never leaves the phone.

Share a voice note from any app (WhatsApp, Telegram, recorder…) and get the transcript back,
or transcribe audio files directly.

## Features

- **Fully offline** — inference runs on-device via whisper.cpp and tinyasr (NDK/JNI, CMake)
- **Two engines, multiple models** — pick the language and the model that fits your device:

  | Model | Size | Speed | RAM |
  |---|---|---|---|
  | TinyASR (per language group) | ~30–38 MB | Very fast | ~120 MB |
  | Whisper Base | ~148 MB | Fast | 1 GB |
  | Whisper Small (Q5_1) | ~190 MB | Medium | 2 GB |
  | Whisper Large-v3 Turbo (Q5_0) ★ | ~574 MB | Good | 3 GB |
  | Whisper Large-v3 (Q5_0) | ~1.1 GB | Very slow | 4 GB |

  Models are downloaded on demand from Hugging Face and managed in-app
- **Share target** — send audio from any app via the Android share sheet
- **75+ languages** — pick a language manually or use auto-detect across the languages of your selected model
- **App in your language** — UI available in English, Portuguese and Spanish
- **Transcription history** — stored locally in a Room database
- **Copy / share results** — transcripts can be shared back out to other apps
- Material 3 UI (Jetpack Compose)

## Languages

The UI automatically follows the device language (English, Portuguese or Spanish).
The transcription language defaults to the device language too and can be changed at any time
in the model picker sheet — including auto-detect for multilingual audio.

## Requirements

- Android 8.0+ (API 26)
- `armeabi-v7a` or `arm64-v8a` device

## Install

Download the latest signed APK from
[GitHub Releases](https://github.com/diegosoriarios/Awedio/releases).

## Building from source

The whisper.cpp and tinyasr dependencies are git **submodules** — clone recursively:

```bash
git clone --recursive https://github.com/diegosoriarios/Awedio.git
```

tinyasr is compiled from source with Rust for the Android targets:

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi
```

Then open in Android Studio or:

```bash
./gradlew assembleDebug
```

NDK 28.2.13676358, CMake, and Rust (with the Android targets above) are required.
The NDK can be installed via Android Studio SDK Manager; Gradle invokes cargo to build
`libtinyasr.a` for each ABI before linking the JNI libraries.

## Release process

CI (`.github/workflows/release.yml`) builds a signed release APK on `v*` tags or manual
dispatch and publishes it to GitHub Releases. Requires the `KEYSTORE_BASE64`,
`KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` secrets.

## Screenshots

_Coming soon_

## License

_None yet — all rights reserved until a license is chosen._