# LiveSubs

Live translated captions over anything playing on an Android phone, using
[whisper.cpp](https://github.com/ggml-org/whisper.cpp) fully on-device.

- Captures phone audio (Android 10+ playback capture), or the microphone as a fallback
- Splits speech into short chunks at pauses, runs Whisper in **translate** mode
  (auto-detects the spoken language, outputs English)
- Shows captions in a draggable floating box over other apps

## Install
Every push to `main` builds an APK with GitHub Actions. Open the repo's
**Releases** page on your phone, download `LiveSubs.apk`, and open it.

## First run
1. Pick a model (Small recommended) and tap **Download model**
2. Tap **Start captions**, allow "display over other apps", microphone, and notifications
3. For phone audio, accept the screen-capture prompt and choose **Entire screen**
4. Open your stream

## Build locally
Open the folder in Android Studio and press Run (it will install the NDK if needed).
Use the **release** build variant for best speed.

## Layout
- `app/src/main/cpp/livesubs_jni.c`: JNI bridge to whisper.cpp
- `app/src/main/cpp/whisper.cpp/`: vendored whisper.cpp v1.9.6 (CPU only)
- `app/src/main/java/com/livesubs/app/`
  - `CaptionService.kt`: audio capture, chunking, transcription loop
  - `Audio.kt`: 48→16 kHz resampler, speech segmenter, hallucination filter
  - `CaptionOverlay.kt`: floating caption window
  - `MainActivity.kt`: settings + permissions
  - `Models.kt`: model download from Hugging Face
