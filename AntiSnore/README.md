# AntiSnore Android

AntiSnore 1.0 is a native Kotlin/Jetpack Compose Android prototype for local snore-like sound monitoring and haptic reminders.

## Features
- Local microphone capture using `AudioRecord` (16 kHz mono PCM).
- RMS level estimate in dBFS and Hamming-windowed radix-2 FFT band-energy ratio (80–1500 Hz).
- Event duration and rolling 60-second event count thresholds.
- AND / OR threshold modes, vibration duration and cooldown settings.
- Microphone foreground service with persistent notification.
- Dark Jetpack Compose UI; no raw audio recording or upload.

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
This is a heuristic prototype, not a clinically validated snore classifier. The FFT feature is a broad low-frequency energy ratio, not a trained acoustic model; fans, speech, pets, and other sounds can cause false positives. `dBFS` is a digital signal level relative to full scale, **not calibrated dB SPL**. Device microphones and automatic gain control vary, so tune the threshold in the actual sleeping environment. A production release should add a calibration flow, adaptive noise floor, stronger classifier, robust event segmentation, foreground-service recovery, and device testing.

The current threshold behavior:
- **AND**: event duration, event peak level, and rolling event count must all pass.
- **OR**: any one of those conditions can pass.
- Frequency is counted over a rolling 60-second window.
- One vibration is issued per qualifying event, subject to the configured cooldown.

This app is a behavioral reminder only. It does not diagnose or treat obstructive sleep apnea. If there are witnessed breathing pauses, gasping/choking, or significant daytime sleepiness, seek medical assessment.
