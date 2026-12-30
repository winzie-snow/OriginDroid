# OriginDroid

OriginDroid is an experimental ARM64 Android app. The goal is to run Vivo OriginOS 5 on the Meizu Lucky 08. **[OriginDroid 0.5](https://github.com/winzie-snow/OriginDroid/actions/runs/52512438210) booted Android 13 on this phone.** The owner confirmed the home screen, guest app drawer, Settings, scrolling and Home navigation. The same container restarted without reimporting the package, and touch worked again. Both phone reports reached Android startup completion. The second recorded a clean stop. See the [Android 15 plan](HANDOFF.md#generic-android-15-plan) for the next experiment.

It runs guest ARM64 instructions directly on the host CPU, inside the ordinary app UID, sharing the phone kernel. It includes the rootless engine from [Wayondroid 99f64b1](https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c). There is no guest kernel, ramdisk, CPU translation, hypervisor, streaming, root request or external companion app.

## Check the Android runtime in OriginDroid Test 0.14

On the Meizu, 0.13 verified all five repaired X100 images and listed their filesystems. ART and the runtime are packaged inside compressed files. This test reads their contents offline. Keep your 0.5 container and your repaired ZIP. Install **OriginDroid-native** in its separate 0.14 slot. It has no internet permission.

1. Leave 10 GB of internal storage free. From **Firmware → Choose firmware file**, select the repaired **OriginDroid-PD2309-…zip** in **Downloads/OriginDroid**.
2. Tap **Check Android runtime** and keep OriginDroid open. It checks the ZIP, reconstructs each of the five images in turn and opens the two core modules in temporary files. Closing each file releases the space.
3. Tap **Copy preview**. Review and share just the text, including any errors. Look for the module versions, linker64, libc.so, libart.so and Zygote lines. The ZIP stays on the phone. No .vrom, new download or firmware installation is needed.

The same button inspects a locally obtained raw or Android sparse **system.img**. Standalone images support ext4 extents and uncompressed EROFS data. The native EROFS decoder is reserved for the verified X100 scan. Only the Android 13 guest can start. See [scope and limitations](HANDOFF.md#014--read-android-runtime-modules).

## X100 ZIP repair in OriginDroid Test 0.12

The [0.11 Meizu scan](HANDOFF.md#012--resume-the-x100-repair-over-wi-fi) stopped at 52 mismatches totaling 1,076,507,804 bytes. Nothing downloaded. Keep the original X100 China 15.1.21.3 ZIP and the working 0.5 installation. The 0.12 repair APK installs alongside both previous versions. It needs no .vrom.

1. Leave 11 GB free and connect to Wi-Fi. Install the APK from the `OriginDroid-repair` artifact. Tap **Choose X100 ZIP** and select the original local ZIP. Scanning is offline.
2. Review the affected partitions and remaining bytes. Tap **Download … & repair** and keep OriginDroid open. The reported 52-chunk scan permits 1,026.64 MiB. Other scans retain the 256 MiB cap. No files are uploaded. Mobile data and VPN routes are blocked.
3. If interrupted, tap **Check progress offline** or choose the same ZIP again after reopening. Verified chunks are reused. An unfinished chunk restarts. Check the remaining total before tapping again. Once all replacements are saved, **Verify & save offline** needs no connection.
4. The app checks five Android images, the payload CRC and the full ZIP. Only a verified copy that also passes read-back appears in **Downloads/OriginDroid**. Completed chunks are cleared on success or manually with **Clear saved chunks**. Share the result screen only. Never flash this ZIP.

The repair build excludes the guest engine. The ordinary guest build has no internet permission. Even a complete match cannot establish authenticity or boot support.

## Try it on the phone

1. Keep the original .vrom and any reports outside app storage. The 0.14 debug build installs as **OriginDroid Test 0.14** alongside earlier builds. Keep 0.5 for the existing guest. For the X100 inventory, skip the container steps. A successful [ARM64 build](https://github.com/winzie-snow/OriginDroid/actions/workflows/android.yml) provides it in the `OriginDroid-native` artifact with the corresponding source ZIP.
2. Open **OriginDroid → Containers → Import .vrom → Choose .vrom**. Pick your trusted `Waydroid-13-arm64-only.vrom` from Downloads. Import creates one private container and leaves the original alone. Allow roughly 12 GB free for import, extraction and guest data.
3. Tap **Start** and stay in the app. Initial extraction and compilation can take several minutes. The guest init timeout is 15 minutes after preparation. The animation and the Android completion signal are separate from a usable home screen.
4. If Zygote aborts, wait about 10 seconds for the extra sample. Tap **Share logs**, review the text, then tap **Share logs** to choose a destination. The latest report is available from Containers after the guest stops. Share it before the next Start replaces it.
5. At the guest home screen, swipe up, open Settings, scroll and tap the guest Home circle. Save any report you want to keep before the next session. Tap **Stop**, wait for **Ready**, then **Start** the same container and check the home screen again.

The guest shares the app's permissions. Use a trusted, non-sensitive test image. Checksums from the archive detect accidental corruption. They do not authenticate its publisher. The log filter is best effort. Review reports privately before sharing. No automatic uploads or network permission are needed.

The 0.5 runtime uses `dev.winzie.origindroid.runtime`. The 0.14 test APK uses `dev.winzie.origindroid.runtime.test14` with separate storage. Each is self-contained. CI signs debug builds with temporary keys. Preserve your source file and logs before changing builds. Clearing app storage or uninstalling removes the app's private container.

## Supported input

A no-ramdisk Waydroid ZIP with exactly `manifest.json`, raw ext `system.img` and `vendor.img`. The manifest must declare Android 13, API 33, ARM64 only, and SHA-256 for each image. See the [tested package and previous device results](docs/wayondroid-baseline.md).

## Other offline OTA checks

Open **OriginDroid Test 0.14 → Firmware → Choose firmware file** on the original local ZIP or payload.bin. **Copy preview** copies the displayed details without the file or its location. Review before sharing. No guest import or Start is needed. Keep the working Android 13 install. Uninstalling to change signing keys erases its private container.

**X100 test.** Look under **vendor** for **Vendor check** at block 196608. The preview compares two complete reads of the operation with its declared hash. If both match it tries decoding in isolation. This diagnostic is for the original damaged file. Skip it for the repaired copy.

**Check image hashes** runs the optional full pass. Wait for **Verified** before copying that result. A quick check only covers one operation. If a full pass encounters a bad operation, it reports the input checks separately and leaves that image unverified. The pass may take several minutes. Cancel at any time. No images are written. See [the 0.9 notes](HANDOFF.md#09--isolate-the-vendor-failure) for how to interpret the results.

For a seekable Android OTA v2 ZIP, the app reads the ZIP or ZIP64 index, available Android metadata and the bounded payload manifest. It reports device and build identifiers, Android version, update type indicators and partitions when available. Android 15 alone cannot establish OriginOS 5. A streaming provider may allow only the original header preview. Saving a record keeps only the name and format. This does not install, flash or boot the firmware.

## Build and test

Use a Linux development machine with JDK 17, Android SDK 37, NDK 28.2.13676358, CMake 3.22.1, Git, GNU patch, C11 and C++17 compilers, zlib development headers and Python 3.10+. The APK targets Android 15, API 35, with minSdk 31. Gradle is pinned by the wrapper.

For a Git checkout, run `bash scripts/prepare-engine.sh` to fetch and verify the exact engine and decoder revisions. The supplied `OriginDroid-source.zip` already contains the pinned Wayondroid, Zstandard, liberofs and LZ4 sources and `REVISIONS.txt`. Skip the fetch when using that ZIP. Run the following in the project root on the development machine.

```sh
python -m unittest discover -s tests -v
python3 scripts/smoke.py
./gradlew :app:testDebugUnitTest :app:assembleDebug
python3 scripts/verify_apk.py app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testRepairUnitTest --tests '*RepairTest' :app:assembleRepair
python3 scripts/verify_repair.py app/build/outputs/apk/repair/app-repair.apk
```

To include the independently formatted filesystem and nested APEX fixtures on Linux, install erofs-utils with LZ4 support and e2fsprogs, set `export ORIGIN_FS_FIXTURES="$(mktemp -d)"` and run `bash scripts/test-filesystems.sh "$ORIGIN_FS_FIXTURES"` before Gradle. CI generates them in temporary storage.

The build applies the OriginDroid descriptor patch to a temporary copy of the pinned sources. The ordinary suite uses generated data and temporary Linux descriptors. The [separate full-size check](.github/workflows/check-import.yml) temporarily reconstructs the PR #2 Android 13 package on a clean runner, runs the Kotlin import on the JVM and discards the images. No CI job claims a phone boot. `OriginDroid.py` remains an optional developer tool for offline OTA header inspection.

See [HANDOFF.md](HANDOFF.md) for project status and [NOTICE.md](NOTICE.md) for attribution. OriginDroid is distributed under the [GNU GPL version 3](LICENSE). Do not commit guest images, firmware, private logs or keys.
