# OriginDroid

OriginDroid is an experimental ARM64 Android app. The goal is to run Vivo OriginOS 5 on the Meizu Lucky 08. **[OriginDroid 0.5](https://github.com/winzie-snow/OriginDroid/actions/runs/52512438210) booted Android 13 on this phone.** The owner confirmed the home screen, guest app drawer, Settings, scrolling and Home navigation. The same container restarted without reimporting the package, and touch worked again. Both phone reports reached Android startup completion. The second recorded a clean stop. See the [Android 15 plan](HANDOFF.md#generic-android-15-plan) for the next experiment.

It runs guest ARM64 instructions directly on the host CPU, inside the ordinary app UID, sharing the phone kernel. It includes the rootless engine from [Wayondroid 99f64b1](https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c). There is no guest kernel, ramdisk, CPU translation, hypervisor, streaming, root request or external companion app.

## Test Android 15 Zygote preload in OriginDroid Test 0.39

**0.34 passed the Zygote listener test on the Meizu Lucky 08.** The PD2309 guest loaded its Vivo runtime and passed the Android 15 framework checks. Both private Zygote sockets listened for one second with preload deferred. The supervisor stopped and reaped the child, the registry stopped and temporary files were removed. Only the 0.5 Android 13 guest has reached a usable home screen.

**0.38 initialized Typeface.** The guest read back the Vivo OS version, and the framework tool passed its ICU and Typeface checks. Eager Zygote progressed into the media classes. Android reported a missing `libmedia_jni.so` and a font configuration read error. The main thread ran out of Java heap during preload. Neither listener was confirmed in this run.

**0.39 tests a 256 MiB Java heap limit in the private guest.** The test checks the property through guest Bionic and reports the framework tool's actual Java heap limit. It stages the media JNI library with its dependencies and checks the origin of its JNI entry point. On PD2309, when the legacy font name is a link, the test ignores its target and supplies a separate, read-only copy of the verified fallback configuration if the format is recognized. The original class list remains intact. **Run Zygote test** keeps the lazy path.

1. Install **OriginDroid Test 0.39** alongside the previous builds. Keep 0.5 installed and leave 12 GB free. No uninstall, .vrom import, network access or new firmware download is needed.
2. In **Firmware → Choose firmware file**, select the repaired **OriginDroid-PD2309-…zip** in **Downloads/OriginDroid**. Selecting it only previews the file.
3. Tap **Run preload test** once and keep the app open. It repeats the framework and Java Binder checks first. The original ZIP stays unchanged.
4. Tap **Copy preview** and review the report before sharing. Include **Media JNI lookup**, the **dalvik.vm.heapsize** and **Java heap limit** lines, **Preload · font config**, **Font check**, and the section from **Preparing guest Zygote** to the end, including any **Caused by** and **Java stack sample** lines. If preparation stops earlier, include the first failure and its diagnostics.

**Zygote preload test passed** requires the supervisor to observe the class list read and close, the framework resource APK open, both private sockets listening for one second and the child stopped and reaped. Android must also report preload completion. This confirms the startup phase returned. Android can skip individual classes, so look for any class warnings. Check for **Registry test passed** and **Temporary test files removed** too. No commands go to Zygote. No Android init, system_server, app launch or launcher is requested. See the [test notes](HANDOFF.md#039--eager-heap-and-media-jni).

**Run framework test** still ends after the tool and registry checks. **Run Binder test**, **Run ART test** and **Run ARM64 test** remain available independently. All six tests also accept the original ARM64 AOSP ZIP ending in **61d23231.zip** from [Google's Android 15 QPR2 list](https://developer.android.com/topic/generic-system-image/releases). Use a lawfully obtained copy under its terms. The app checks the complete archive before preparing system.img. Raw images support inspection only.

## X100 ZIP repair in OriginDroid Test 0.12

The [0.11 Meizu scan](HANDOFF.md#012--resume-the-x100-repair-over-wi-fi) stopped at 52 mismatches totaling 1,076,507,804 bytes. Nothing downloaded. Keep the original X100 China 15.1.21.3 ZIP and the working 0.5 installation. The 0.12 repair APK installs alongside both previous versions. It needs no .vrom.

1. Leave 11 GB free and connect to Wi-Fi. Install the APK from the `OriginDroid-repair` artifact. Tap **Choose X100 ZIP** and select the original local ZIP. Scanning is offline.
2. Review the affected partitions and remaining bytes. Tap **Download … & repair** and keep OriginDroid open. The reported 52-chunk scan permits 1,026.64 MiB. Other scans retain the 256 MiB cap. No files are uploaded. Mobile data and VPN routes are blocked.
3. If interrupted, tap **Check progress offline** or choose the same ZIP again after reopening. Verified chunks are reused. An unfinished chunk restarts. Check the remaining total before tapping again. Once all replacements are saved, **Verify & save offline** needs no connection.
4. The app checks five Android images, the payload CRC and the full ZIP. Only a verified copy that also passes read-back appears in **Downloads/OriginDroid**. Completed chunks are cleared on success or manually with **Clear saved chunks**. Share the result screen only. Never flash this ZIP.

The repair build excludes the guest engine. The ordinary guest build has no internet permission. Even a complete match cannot establish authenticity or boot support.

## Try it on the phone

1. Keep the original .vrom and any reports outside app storage. The 0.39 debug build installs as **OriginDroid Test 0.39** alongside earlier builds. Keep 0.5 for the existing guest. For the X100 inventory, skip the container steps. A successful [ARM64 build](https://github.com/winzie-snow/OriginDroid/actions/workflows/android.yml) provides it in the `OriginDroid-native` artifact with the corresponding source ZIP.
2. Open **OriginDroid → Containers → Import .vrom → Choose .vrom**. Pick your trusted `Waydroid-13-arm64-only.vrom` from Downloads. Import creates one private container and leaves the original alone. Allow roughly 12 GB free for import, extraction and guest data.
3. Tap **Start** and stay in the app. Initial extraction and compilation can take several minutes. The guest init timeout is 15 minutes after preparation. The animation and the Android completion signal are separate from a usable home screen.
4. If Zygote aborts, wait about 10 seconds for the extra sample. Tap **Share logs**, review the text, then tap **Share logs** to choose a destination. The latest report is available from Containers after the guest stops. Share it before the next Start replaces it.
5. At the guest home screen, swipe up, open Settings, scroll and tap the guest Home circle. Save any report you want to keep before the next session. Tap **Stop**, wait for **Ready**, then **Start** the same container and check the home screen again.

The guest shares the app's permissions. Use a trusted, non-sensitive test image. Checksums from the archive detect accidental corruption. They do not authenticate its publisher. The log filter is best effort. Review reports privately before sharing. No automatic uploads or network permission are needed.

The 0.5 runtime uses `dev.winzie.origindroid.runtime`. The 0.39 test APK uses `dev.winzie.origindroid.runtime.test39` with separate storage. Each is self-contained. CI signs debug builds with temporary keys. Preserve your source file and logs before changing builds. Clearing app storage or uninstalling removes the app's private container.

## Supported input

A no-ramdisk Waydroid ZIP with exactly `manifest.json`, raw ext `system.img` and `vendor.img`. The manifest must declare Android 13, API 33, ARM64 only, and SHA-256 for each image. See the [tested package and previous device results](docs/wayondroid-baseline.md).

## Other offline OTA checks

Open **OriginDroid Test 0.39 → Firmware → Choose firmware file** on the original local ZIP or payload.bin. **Copy preview** copies the displayed details without the file or its location. Review before sharing. No guest import or Start is needed. Keep the working Android 13 install. Uninstalling to change signing keys erases its private container.

**X100 test.** Look under **vendor** for **Vendor check** at block 196608. The preview compares two complete reads of the operation with its declared hash. If both match it tries decoding in isolation. This diagnostic is for the original damaged file. Skip it for the repaired copy.

**Check image hashes** runs the optional full pass. Wait for **Verified** before copying that result. A quick check only covers one operation. If a full pass encounters a bad operation, it reports the input checks separately and leaves that image unverified. The pass may take several minutes. Cancel at any time. No images are written. See [the 0.9 notes](HANDOFF.md#09--isolate-the-vendor-failure) for how to interpret the results.

For a seekable Android OTA v2 ZIP, the app reads the ZIP or ZIP64 index, available Android metadata and the bounded payload manifest. It reports device and build identifiers, Android version, update type indicators and partitions when available. Android 15 alone cannot establish OriginOS 5. A streaming provider may allow only the original header preview. Saving a record keeps only the name and format. This does not install, flash or boot the firmware.

## Build and test

Use a Linux development machine with JDK 17, Android SDK 37 with Build Tools including D8, NDK 28.2.13676358, CMake 3.22.1, Git, GNU patch, GNU Make, C11 and C++17 compilers, zlib development headers and Python 3.10+. The APK targets Android 15, API 35, with minSdk 31. Gradle is pinned by the wrapper.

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

The build applies the OriginDroid descriptor patch to a temporary copy of the pinned sources. The ordinary suite uses generated data and temporary Linux descriptors. On x86-64 Linux the host test also runs the pinned loader with the host dynamic linker, libc and sha256sum inside a disposable tree. It also tests a fresh two-process message with the private Binder driver, rejects a missing socket and checks a driver with no manager. A Linux fixture exercises both Zygote modes with the production loader, including missing input observations, early exits and cleanup. The --fixture-copy switch for restricted developer hosts skips the native trial and uses a fixture for trace copying. The [separate full-size check](.github/workflows/check-import.yml) temporarily reconstructs the PR #2 Android 13 package on a clean runner, runs the Kotlin import on the JVM and discards the images. No CI job claims a phone boot. `OriginDroid.py` remains an optional developer tool for offline OTA header inspection.

See [HANDOFF.md](HANDOFF.md) for project status and [NOTICE.md](NOTICE.md) for attribution. OriginDroid is distributed under the [GNU GPL version 3](LICENSE). Do not commit guest images, firmware, private logs or keys.
