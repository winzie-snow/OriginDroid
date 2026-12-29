# OriginDroid handoff · 2026-12-29

## Current milestone

The owner approved GPL-3.0 and integrating the ARM64 rootless engine from [Wayondroid 99f64b1](https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c). The new `feat/native-runtime` branch is based on [PR #1](https://github.com/winzie-snow/OriginDroid/pull/1) at `29b0ebf6`. It keeps the [PR #2](https://github.com/winzie-snow/OriginDroid/pull/2) research and phone results in [the baseline record](docs/wayondroid-baseline.md). Both prior branches remain separate and unmerged.

## Meizu phone test of OriginDroid 0.2

The owner's private report from the [integrated build](https://github.com/winzie-snow/OriginDroid/actions/runs/52466188381) shows OriginDroid started the Android 13 guest. Init ran, servicemanager was active, Wayland connected and SurfaceFlinger entered boot animation. Zygote started ART. The guest crash buffer and tombstone agree that Zygote aborted with `(system_server) Unable to stat 4` while constructing its file descriptor table in `ForkCommon` before the system_server fork. Init restarted Zygote. The app captured the failure and the owner shared it from the phone. No system_server fork, boot completion, usable launcher, touch or clean stop is confirmed.

The earlier statsd linker failure for `libstatssocket.so` belongs to another process. Track that separately. This patch only addresses the reproducible Zygote stage. The earlier unmodified Wayondroid test showed SIGABRT without the reason.

### 0.3 candidate, awaiting a phone test

[LineageOS 20 fd_utils.cpp](https://github.com/LineageOS/android_frameworks_base/blob/lineage-20.0/core/jni/fd_utils.cpp) enumerates open descriptors, closes the directory and then calls `fstat` on the remaining descriptors. The failure message omits errno. Descriptor 4 identifies a slot in that run. Its type and why the stat failed are unknown.

- `scripts/native_tools.py` checks the hashes of two pinned sources and applies `scripts/guest-fd.patch` to a temporary build copy. `origin_fd.h` handles scans of the caller's own fd directory in guest app_process. A record is stale only if both F_GETFD and fstat report EBADF. The handler leaves other processes' listings alone and does not special-case fd 4.
- On a live descriptor with a supported compatibility or transient error, try one equivalent kernel stat operation using the descriptor itself. Preserve permission failures, invalid pointers and reserved-descriptor handling. No replacement metadata or changes to Zygote's validation.
- The private report now includes numeric `origin-fd` rows. Match pid and fd to the abort. `scan` reports the directory descriptor and batch length. `stale` records a closed entry. For `fstat` or `fstatat`, errno is the original positive error, getfd is the flags or negative error, and result is zero for recovered metadata or the negative error passed to the guest. A missing row cannot establish the cause. The scan cannot prevent a later close by another thread.
- First retest with the same existing Android 13 package. If the error recurs, share the report privately before starting again. Look for a system_server creation message and the next concrete failure before making another change. Only the owner can verify a usable launcher and guest touch.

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
- No emulator or physical guest launch took place in these checks. The previous animation and the OriginDroid 0.2 crash are owner reports on a Meizu Lucky 08, Android 15, API 35, QTI SM7435, ARM64, 4096-byte pages. The 0.3 Linux test used real file descriptors with a deliberate close and injected stat errors. It checked real returned metadata, retained permission errors, and numeric logs. It cannot prove a phone fix.

## Next steps in order

1. Follow [Try it on the phone](README.md#try-it-on-the-phone). Keep the current `.vrom` and use the project app only. Share the first report privately before retrying. Match the Zygote PID and timestamp to the fatal line, crash buffer or tombstone. If a different earlier failure occurs, record that first. Fix one confirmed blocker at a time.
2. Verify the Android 13 launcher is usable on this phone. Check guest Settings, scroll and clean stop.
3. Only then attempt generic Android 15 ARM64. Record loader, calls, Binder, init, servicemanager, Zygote, system_server, SurfaceFlinger, boot property, launcher and input.
4. Inventory a legally obtained full Vivo firmware offline. Compare framework, SystemUI, product, system_ext, vendor services and device hardware dependencies before attempting OriginOS 5. Compatibility remains unknown.
5. After that milestone address restart, deletion, multiple containers, storage guarantees, GPU acceleration, up to 120 Hz, keyboard, audio, network and guest APK installation.
