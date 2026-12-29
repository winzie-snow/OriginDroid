# OriginDroid handoff · 2026-12-29

## Current milestone

The owner approved GPL-3.0 and integrating the ARM64 rootless engine from [Wayondroid 99f64b1](https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c). The new `feat/native-runtime` branch is based on [PR #1](https://github.com/winzie-snow/OriginDroid/pull/1) at `29b0ebf6`. It keeps the [PR #2](https://github.com/winzie-snow/OriginDroid/pull/2) research and phone results in [the baseline record](docs/wayondroid-baseline.md). Both prior branches remain separate and unmerged.

**First unresolved guest failure on the Meizu** — the primary Zygote service received signal 6 (SIGABRT) and init restarted it. The phone was running the earlier unchanged Wayondroid APK. It reached moving LineageOS animation, guest init and a connected Wayland client. The task profile warning and later power write failures do not identify the abort cause. The earlier debug shell returned UID 0 and the external collector stopped. No further shell debugging is needed for this integration.

**This OriginDroid build has no phone result yet.** A guest frame, animation or `sys.boot_completed` marker alone cannot establish a usable launcher. Record those observations separately.

## Changes in the integrated app

- OriginDroid targets API 35 and uses its own application ID `dev.winzie.origindroid.runtime` to preserve existing preview installs. The older firmware preview remains read-only. Its records cannot be started.
- `Vrom.kt` imports a local Android 13 ARM64-only Waydroid package to temporary private storage. It checks the entry set, filesystem headers, manifest and both SHA-256 values before publishing a single container. The engine then extracts the two filesystems in userspace. Never import untrusted code.
- The build fetches the exact upstream commit. CMake selects the rootless runtime, userspace Binder, native ARM64 loader, software display, input, and required service helpers. No host privilege escalation, device changes, CPU translator, hypervisor, other app or network service is part of the launch path.
- `GuestModel.kt` starts `liborigin_engine.so` as an app-UID child. Both reject privileged host identities. The driver rejects ramdisks, starts the pinned instance, polls it and sends shutdown through its normal teardown. Internal guest identities are virtual. The host processes remain ordinary app processes. The upstream audio helper is bundled as a runtime dependency. Audio functionality remains unverified.
- The test uses 576 × 1280, 60 Hz software display and a 3072 MiB guest memory budget. `GuestScreen.kt` presents shared frames through the native display bridge and forwards touch to the Wayland input socket. Returning to Containers leaves the guest active. Use Stop to end it.
- The guest log stream begins during startup. When unavailable, the driver periodically requests a guest log snapshot. The first detected Zygote abort triggers dedicated crash and combined log samples. `BootReport.kt` also reads guest kmsg, helper logs and matching text tombstones. It preserves early failure context in the latest private report, `files/reports/OriginDroid-boot.txt`. An abort reason can be missing if Android never wrote one. The shared attachment contains only the frozen report reviewed in the app. Raw logs stay local. Review redactions before sending.
- The APK carries the GPL and TAWC notices. CI ships corresponding sources, the original revision and notices alongside the APK. The build uses a disposable debug signing key. Never commit a key, image, device dump or private log.

## Evidence

- The [integrated build at fabba958](https://github.com/winzie-snow/OriginDroid/actions/runs/52465688910) passed signing and ARM64 packaging checks. Thirteen JVM tests passed. The full-size import test is skipped in the regular suite and ran [separately](https://github.com/winzie-snow/OriginDroid/actions/runs/52465023859) using the real PR #2 package, 1,868,849,882 bytes, on the JVM. The input files were temporary. The importer has not changed since that test.
- The native host test sends generated pixels through the pinned software framebuffer writer and reader and synthetic taps through the upstream input parser. JVM fixtures cover bad images, atomic import, log rotation, redaction, crash-buffer priority and touch formatting. Five local Python diagnostics tests passed. See [build instructions](README.md#build-and-test) and [the branch workflow](https://github.com/winzie-snow/OriginDroid/actions/workflows/android.yml?query=branch%3Afeat%2Fnative-runtime) for the latest artifacts.
- No emulator or physical guest launch took place in these checks. The prior animation and Zygote loop are owner observations on a Meizu Lucky 08, Android 15, API 35, QTI SM7435, ARM64, 4096-byte pages. The integrated app still needs a real import, launch, report, display, touch and stop test.

## Next steps in order

1. Follow [Try it on the phone](README.md#try-it-on-the-phone). Keep the current `.vrom` and use the project app only. Share the first report privately before retrying. Match the Zygote PID and timestamp to the fatal line, crash buffer or tombstone. If a different earlier failure occurs, record that first. Fix one confirmed blocker at a time.
2. Verify the Android 13 launcher is usable on this phone. Check guest Settings, scroll and clean stop.
3. Only then attempt generic Android 15 ARM64. Record loader, calls, Binder, init, servicemanager, Zygote, system_server, SurfaceFlinger, boot property, launcher and input.
4. Inventory a legally obtained full Vivo firmware offline. Compare framework, SystemUI, product, system_ext, vendor services and device hardware dependencies before attempting OriginOS 5. Compatibility remains unknown.
5. After that milestone address restart, deletion, multiple containers, storage guarantees, GPU acceleration, up to 120 Hz, keyboard, audio, network and guest APK installation.
