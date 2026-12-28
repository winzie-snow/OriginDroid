# OriginDroid

Research goal: run OriginOS 5 (Android 15, API 35, ARM64) inside a normal Android app on a Meizu Lucky 08 without root or flashing.

**Current status** — Android diagnostic preview and a Python OTA inspector. No guest runtime, firmware extraction or confirmed OriginOS boot. The Android app targets Android 15 (API 35) and runs on ARM64 Android 12+.

## Android preview

Download the **OriginDroid-debug** artifact from a successful [Debug APK workflow](https://github.com/winzie-snow/OriginDroid/actions/workflows/android.yml). Extract the ZIP and open the debug APK on a test phone. Each CI run may use a different debug signing key.

- **Device** shows Android version, ABI, chip, kernel, memory, storage and display. Copy the report to review it before sharing. No device serial, account, file path or network identifier is collected.
- **Firmware** previews a local A/B OTA ZIP, a v2 payload.bin or a partition image. ZIP previews stop at the first recognised payload or image, 200 entries or 2 MiB of compressed or decoded data. Later entries may be absent. The system picker grants temporary access to the selected file.
- **Containers** stores the selected filename and format in app-private storage. Removing a record keeps the original file. Start stays disabled until a runtime exists.

## Build and test

Use JDK 17, Android SDK 37, NDK 28.2.13676358 and CMake 3.22.1. The Gradle wrapper pins Gradle 9.8.0. From the repository root run

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

The ARM64 output is `app/build/outputs/apk/debug/app-debug.apk`. On Windows use `gradlew.bat`. Pull requests and manual CI runs also build an x86_64 test APK for a clean Android 15 emulator. The emulator checks the app interface only.

## Python diagnostics

Use Python 3.10+ with the standard library. In Termux install Python with `pkg install python`. From the repository root run

```sh
python OriginDroid.py
python OriginDroid.py /path/to/update.zip
python -m unittest discover -s tests -v
```

The optional input is a local A/B OTA ZIP containing one payload.bin or a raw v2 payload. The tool reads the manifest and selected Android metadata. An API match does not establish the OriginOS edition, image integrity, hardware compatibility or bootability. Keep device reports local.

## Development

Start with [the project handoff](HANDOFF.md). Use a separate branch for each task and include the tests run in the pull request. GitHub Actions runs synthetic tests without firmware. No external runtime code is bundled.
