# AntiSnore Android

AntiSnore 1.0 is a native Kotlin/Jetpack Compose Android prototype for local snore-like sound monitoring and haptic reminders.

## Features
- Local microphone capture using `AudioRecord` (8 kHz mono PCM).
- RMS level estimate in dBFS followed by a Hamming-windowed radix-2 FFT band-energy ratio (80-1500 Hz).
- FFT is only run for frames whose RMS level reaches the configured volume threshold.
- Event duration and rolling 60-second event count thresholds.
- AND / OR threshold modes, vibration duration and cooldown settings.
- Microphone foreground service with persistent notification.
- Dark Jetpack Compose UI; no raw audio recording or upload.

## Low-power implementation notes
- Uses 2048-sample frames at 8 kHz (about 256 ms per frame).
- Uses blocking `AudioRecord.read()`; it does not continuously poll the recorder.
- Performs a low-cost RMS gate before spectral analysis, skipping FFT on quiet frames.
- Reuses FFT work arrays and precomputes the Hamming window, bit-reversal order and FFT twiddle factors once per monitoring session.
- Reads preference values once at startup and refreshes them every two seconds so settings can still be changed while monitoring.
- Batches event/statistics writes instead of writing for every detected event.
- Does not acquire a `WakeLock`; the unused `WAKE_LOCK` permission was removed.

The lower sample rate is appropriate for the current 80-1500 Hz feature band, but microphone frequency response and vendor audio processing differ by device. Verify detection quality and overnight battery use on the target phones before release. The 3-5% overnight figure is an aspirational target, not a measured or guaranteed result.

## Build

Requirements: Android Studio Ladybug or newer, JDK 17, Android SDK Platform 35, Android Gradle Plugin 8.7.3.

1. Open this folder (`AntiSnore`) in Android Studio.
2. Allow Gradle sync and install missing Android SDK components if prompted.
3. Select `app` and run on a physical Android phone, or use **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
4. Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`.

The project is configured for `minSdk 26` and `targetSdk 35`.

## First run
- Grant microphone permission; grant notifications permission on Android 13+.
- Start monitoring while the app is visible. Android requires microphone foreground services to be started from a user-visible activity.
- Place the phone near the bed, with its microphone unobstructed.
- Keep the phone charging for long overnight sessions. Battery optimization and manufacturer-specific background restrictions may still affect long-running monitoring.

## Detection notes and limitations
This is a heuristic prototype, not a clinically validated snore classifier. The FFT feature is a broad low-frequency energy ratio, not a trained acoustic model; fans, speech, pets, and other sounds can cause false positives. `dBFS` is a digital signal level relative to full scale, **not calibrated dB SPL**. Device microphones and automatic gain control vary, so tune the threshold in the actual sleeping environment. Lowering the sample rate and running the FFT only above the RMS gate can change detection sensitivity on some devices; compare event counts and missed events against the previous build during testing.

The current threshold behavior:
- **AND**: event duration, event peak level, and rolling event count must all pass.
- **OR**: any one of those conditions can pass.
- Frequency is counted over a rolling 60-second window.
- One vibration is issued per qualifying event, subject to the configured cooldown.

This app is a behavioral reminder only. It does not diagnose or treat obstructive sleep apnea. If there are witnessed breathing pauses, gasping/choking, or significant daytime sleepiness, seek medical assessment.
