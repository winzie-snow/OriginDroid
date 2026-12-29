# Native Wayondroid test on the Meizu Lucky 08

**The first phone log shows a Zygote abort.** Start with [crash capture](#capture-the-zygote-abort) if the guest is already installed. The build and image checks passed on GitHub Actions. No emulator or phone boot was attempted in those jobs. This test runs the separate, unchanged [Wayondroid app at 99f64b1](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/README.md) with a 64-bit Android 13 guest. Leave OriginDroid and its saved Vivo ZIP alone.

## Prepare the phone

1. Download the [debug artifact](https://github.com/winzie-snow/OriginDroid/actions/runs/52434497385/artifacts/18107769828) from the [build run](https://github.com/winzie-snow/OriginDroid/actions/runs/52434497385) if needed. GitHub may require sign-in. Extract `Wayondroid-99f64b1-debug.apk` if using that ZIP. The direct APK from the chat is the same file. Verify the digest below and install it as **Wayondroid**. If an existing debug installation has a different signing key, stop and preserve its data.
2. Budget about 12 GB of free storage for the downloads, local package, import, extracted guest, compiled apps and data. This is a working estimate. Close other large apps. Use Wi-Fi for roughly 810 MB of downloads.
3. In Termux run the first two commands and grant file access when prompted. Then run the remaining commands in the same session. The helper is pinned to the version exercised in CI. It needs no elevated permissions.

```sh
pkg install python curl
termux-setup-storage
curl -fL 'https://raw.githubusercontent.com/winzie-snow/OriginDroid/af9bf10687770249e5c77af05dc282c8de368b1f/tools/prepare_waydroid13.py' -o "$HOME/way13.py"
cd "$HOME"
echo '047122fdc27563dcfdb6d76bdfee5ce7990b642e9949e71fc1d4709a7b743bb9  way13.py' | sha256sum -c - && python way13.py --dir "$HOME/storage/downloads"
```

Wait for `Import in Wayondroid`. The output is **Downloads/Waydroid-13-arm64-only.vrom**. If the phone's download mirror fails, use a browser to save the exact [system ZIP](https://sourceforge.net/projects/waydroid/files/images/system/lineage/waydroid_arm64_only/lineage-20.0-20260927-VANILLA-waydroid_arm64_only-system.zip/download) and [vendor ZIP](https://sourceforge.net/projects/waydroid/files/images/vendor/waydroid_arm64_only/lineage-20.0-20261022-MAINLINE-waydroid_arm64_only-vendor.zip/download) in Downloads with their original names, then run `python "$HOME/way13.py" --dir "$HOME/storage/downloads" --offline`. Keep the ZIPs compressed. The helper rejects a hash mismatch and refuses to overwrite a prior output.

Alternatively, run `python tools/prepare_waydroid13.py --dir guest` with Python 3.10+ on a computer from this branch, then transfer only the resulting `.vrom` to Downloads. No USB debugging is required for normal use.

## Launch one clean instance

1. Open **Wayondroid → Settings → Display**. Set **On-screen buttons** to **Always visible** and **Guest resolution** to **Low**. Under **Advanced**, turn off **GPU acceleration (experimental)**, **Guest internet access** and **Allow Rooted Instances**. Skip Shizuku. If you want the entire test offline, put the phone in airplane mode with Wi-Fi off after downloading. Avoid personal accounts and untrusted apps in the guest.
2. In **ROMs**, tap the upper-right file-open icon for **Import a .vrom file from storage**. Choose the new `.vrom`. Open **Waydroid 13 ARM64 Vanilla**. Under **Guest ABIs on this device**, verify **arm64-v8a** and **Native**. Check **32-bit app support** is **No**. Stop on a mismatch. Never use a ramdisk, kernel bundle, mixed ABI ROM, Vivo OTA, root mode or QEMU for this test.
3. Tap **Create Instance**. Name it `baseline13`. Set RAM to **3072 MB**, storage to **4096 MB**, CPU cores to **Unlimited** and leave **Enable root** off if shown. Confirm **Create Instance**. These are suggested starting values for this phone.
4. In **Instances**, tap the new card to see its details. Check **Root access → Disabled**, choose **60 Hz** and **Low** resolution, then tap **Launch** once. Reject any request for elevated access and stop if one appears. Record the time. Keep the app in front. First boot extracts files and compiles apps. Upstream allows 900 seconds for guest boot after preparation. If it fails or stalls, collect the evidence below before stopping or retrying.
5. If a home screen appears, unlock or dismiss setup as needed. Open **guest Settings**, scroll, go Back and return Home. Record whether the launcher was visible and whether each touch worked. A host overlay responding alone proves nothing about guest input.
6. Use the overlay **×** to leave the screen while keeping the instance running. If controls are hidden, tap with three fingers. Go to **Instances → baseline13 → Show diagnostics**. Toggle **Hide diagnostics** and **Show diagnostics** to refresh. Copy the selectable text or capture screenshots. Look for both `Engine: rootless (tawcroot)` and `State: running, booted`.
7. After saving evidence, use **Stop** in the instance details and confirm if prompted. Record whether it returns to stopped cleanly. Leave the instance and its logs in place. Do not cycle through repeated starts.

## If the LineageOS logo stays on screen

1. While the instance is active, touch the display with three fingers together. Tap **×** in the bottom row. This [leaves the guest running](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/java/com/hexadecinull/vineos/ui/screens/VMDisplayScreen.kt#L303-L311). The adjacent power icon stops it.
2. Open the instance details, scroll down and tap **Show diagnostics**. Save the engine, state, any last error and the ends of `init.log` and `kmsg`. Note elapsed time and whether the logo moves, freezes or repeatedly starts over. While it is booting, refresh once after about a minute with **Hide diagnostics → Show diagnostics**. Compare timestamps and messages. Repeated service deaths matter more than a single warning.
3. With `State: booting`, give the first run time to compile apps. The [900-second timer](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/rootless/rootless_instance.h#L21) [starts as guest init launches](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/rootless/rootless_instance.cpp#L406-L445) after extraction. A timeout means the helper missed the boot marker. It does not identify which service failed. If the instance has already stopped, save **Last error** first.
4. With `State: running, booted`, the helper saw the marker. If the logo persists, save the guest `logcat` section too and check whether reopening the running display shows a launcher. The [diagnostics code](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/rootless/rootless_instance.cpp#L609-L624) only adds logcat after boot, so its absence during startup is expected.

After saving evidence of a timeout or persistent stall, try one launch of the same instance with unchanged settings, stopping it first if still active. [Upstream reports intermittent stalls](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/README.md#known-limitations). Keep both attempts separate. Preserve the instance and its data.

## Capture the Zygote abort

If init reports signal 6 for Zygote, take a sample while the logo is still moving. If the instance already stopped, run the collector once first to check saved crashes. If that yields no reason, start the same instance once and capture during the animation. Preserve the data and settings. Do not use root.

### On the phone with Termux

Use the host phone's **Developer options → Wireless debugging** on trusted Wi-Fi. Use split screen for Settings and Termux if possible. The commands download only the [collector](https://github.com/winzie-snow/OriginDroid/blob/6353c57006e78d4cff3203249095d16312a05faf/tools/wayondroid_logs.py).

```sh
pkg install android-tools python curl
cd "$HOME"
curl -fL https://raw.githubusercontent.com/winzie-snow/OriginDroid/6353c57006e78d4cff3203249095d16312a05faf/tools/wayondroid_logs.py -o waylog.py
echo '77e2764d7fd1a00c176ddc1f8736bbac4210c85cde9f34d0c0b8de99b5e0c7ed  waylog.py' | sha256sum -c - && python waylog.py --phone --zygote
```

1. Open **Pair device with pairing code**. At step 1, paste the whole **IP address & Port** line below the code in the popup. The port alone also works. If Termux is already paired, press Enter to skip to step 3.
2. Enter the six-digit code only when ADB prompts for it locally. Keep the code private. If you pasted it at step 1, enter the address at the repeated prompt. If you shared the code, close and reopen the popup to get a fresh address and code.
3. Paste **IP address & Port** from the main **Wireless debugging** page. Use this page's current address even if the IP itself looks identical to step 1. The collector takes only the port and always connects to this phone using loopback. Invalid address input repeats the same step. Use USB if local pairing is unavailable.
4. For another sample while paired, run `python "$HOME/waylog.py" --phone --zygote`. Afterward turn off Wireless debugging if enabled for this test. You can forget the Termux pairing on the same settings page.

### If ADB connects but the collector stops at the shell identity check

The collector requires the [ordinary Android debug shell (UID 2000)](https://github.com/aosp-mirror/platform_system_core/blob/android-15.0.0_r1/libcutils/include/private/android_filesystem_config.h). UID 0 means the ADB shell is running as root. The collector stops before reading Wayondroid data and never changes the daemon. This is separate from the guest's rootless engine and its Zygote crash.

1. Use the **current main-page port** for `PORT` in `adb -s 127.0.0.1:PORT shell -T /system/bin/id -u`. If it prints `2000`, proceed to step 3.
2. Only for `0`, you can run `adb -s 127.0.0.1:PORT unroot` to [restart ADB in non-root mode](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/docs/dev/root.md). This may disconnect other debugging sessions. It changes the ADB daemon's mode and leaves the installed root manager alone.
3. Check the main Wireless debugging page again. Run `python "$HOME/waylog.py" --phone --zygote`, press Enter at the first prompt if still paired, then enter the current main-page port. The script reconnects and checks the UID before reading the app's files.
4. If the device keeps returning UID 0 or another unexpected result, stop and share only the message. Keep the UID check in place. Do not enable root in Wayondroid or reset the guest.

### With a computer over USB

Use Android platform-tools and Python 3.10+. Connect only the test phone and authorize the computer for USB debugging. From this branch run `python tools/wayondroid_logs.py --zygote`. No wireless pairing is required.

Both methods check the shell and app identities and refuse ramdisk instances. The optional `--zygote` mode uses the debug app's own [helper client](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/helper/helper_server.cpp#L452-L453) under `run-as`. The [guest command interface](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/rootless/rootless_instance.cpp#L501-L506) accepts requests while booting. The collector issues two fixed, bounded guest logcat reads and checks recent guest text tombstones. It prints a filtered report and saves a copy locally. A missing log or a stale tombstone is inconclusive. This mode has been tested with simulated ADB only.

Share only the relevant redacted lines around **Abort message**, **Check failed**, **JNI DETECTED ERROR**, or the fatal signal and preceding output for that process. If capture fails, share the error without pairing information. See [Android's native crash guide](https://source.android.com/docs/core/tests/debug/native-crash) for interpreting aborts.

## What to send back privately

Include the APK revision, launch time and elapsed time, last screen reached, **Last error** verbatim, and redacted diagnostics from this attempt. Mention launcher, touch and shutdown separately. If stopped, diagnostics may only show a host summary. A generic line about an idle root helper is inconclusive. Never enable that helper. Keep identifying data, complete device dumps, firmware and keys out of Git.

If the app closes before it can show details, an optional [read-only collector](../tools/wayondroid_logs.py) can retrieve a bounded snapshot. On a computer with Python 3.10+, Android platform-tools on PATH and this branch checked out, connect only this phone over USB. If needed, enable USB debugging and authorize only that computer. Run from the repository root while the instance still exists.

```sh
python tools/wayondroid_logs.py
```

With multiple instances, select the local ID for this run using `--instance UUID`. The tool requires a normal Android shell and uses `run-as com.hexadecinull.vineos.debug` to read two markers and up to 32 KiB each of six app log files. It never reads the phone's global logcat. If the device refuses this access, use the on-screen error. Review `phone-output/boot-*.log` locally and remove private data before sharing excerpts. Redaction is partial. Turn off USB debugging afterward if enabled just for this capture. The collector has only been tested with simulated ADB responses.

## Meizu evidence log

The owner's OriginDroid host report lists a MEIZU Lucky 08, QTI SM7435, Android 15 API 35, `arm64-v8a`, kernel `5.10.209-android12-9-g083d7dda3195-ab1749095836` (aarch64), 4096-byte pages, 11.1 GiB RAM, 130.7 GiB free app storage, OpenGL ES 3.2 and a peak display rate of 144 Hz.

**Phone observation.** The owner reported the LineageOS animation still moving under 15 minutes into startup. The same attempt's diagnostics identify the rootless tawcroot engine in the booting state. A Wayland client connected at 576 × 1280 and 60 Hz. Guest init was active. This shows progress through preparation, Binder daemon readiness and frame delivery. Individual Binder operations and Android services have not been independently verified.

**First observed failure is the primary Zygote service.** The log begins during a Zygote restart, then shows init starting the service, creating its sockets, receiving signal 6 (SIGABRT) for the service and running restart actions again. This supports a restart loop. The pinned configuration [selects zygote64](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/rootless/rootless_prep.cpp#L362-L366). The excerpt alone cannot distinguish an abort before exec from an ART failure or another cause. No confirmed system_server, boot marker, launcher, touch or shutdown result is available.

In [LineageOS 20 init](https://github.com/LineageOS/android_system_core/blob/lineage-20.0/init/service.cpp#L514-L525) the task-profile failure is logged and startup proceeds. The denied power writes appear during restart handling after the signal. Neither justifies changing host permissions. Get the guest abort reason and match its time and process before attempting one targeted fix.

| Checkpoint | Evidence to look for in this run |
| --- | --- |
| Import and preparation | Successful import, no ramdisk, correct ABI, helper startup and `prepare.log`. Record early package, resource or helper errors here. |
| Loader execution | `init.log` shows progress into the guest ELF or a specific mapping, interpreter or execution error. A listed library proves only packaging. |
| Syscall layer | Filter or signal-handler setup, a specific syscall failure, or guest progress beyond setup. A single denial may be recoverable. |
| Binder | `binderd.log` and `binderfs/ready` for the daemon, then successful guest service registration or a specific failed transaction. |
| init | Guest second-stage init parsing configuration or starting services in `init.log` or guest `kmsg`. |
| servicemanager | Service manager alive and accepting registrations. Check for repeated deaths. |
| zygote64 | A live 64-bit zygote or an explicit ART startup failure. |
| system_server | Fork from zygote and Android service startup. Look for the first fatal exception. |
| SurfaceFlinger | Compositor and display initialization plus frame delivery via `vine_wl.log` or a visible guest frame. |
| sys.boot_completed | A fresh guest property value of 1, its `run/boot_completed` marker or the helper's `running, booted` state on this launch. |
| Launcher | A visible, stable guest home screen after setup. |
| Touch | Guest Settings opens, scrolls and responds to navigation. |
| Shutdown | Stop returns to the stopped state without an error. |

These are diagnostic checkpoints. The daemon readies before guest init and Android starts some services concurrently. Order events by timestamp. Missing files, a blank frame and a timeout alone cannot localize a fault. Preserve the earliest concrete error and the preceding success, fix only that blocker and repeat the same test. Defer any generic Android 15 guest planning until the Android 13 baseline works. Vivo inventory remains out of scope.

## Why this path meets the native requirement

[Upstream source at the exact build revision](https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c) describes a successful boot on a different host. The conclusion here is based on the implementation. This test runs inside Wayondroid's own Android app UID. No runtime has been linked into OriginDroid.

- **Selection.** [VineVMManager](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/java/com/hexadecinull/vineos/domain/VineVMManager.kt#L77-L156) checks the instance directory for `ramdisk.img`. Its absence selects [the app-UID helper](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/java/com/hexadecinull/vineos/helper/HelperLauncher.kt#L19-L24) with `--rootless`. The ARM64-only manifest on this phone selects native execution without 32-bit translation. The separate legacy branch can invoke `su` and supports a QEMU path. Both violate this project's constraints. Root toggles alone do not select the engine. The unchanged APK retains that legacy code. Only the no-ramdisk path is approved for this test.
- **Processes and loader.** [Preparation](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/rootless/rootless_prep.cpp) extracts the ext filesystems into app-private storage and prepares the guest configuration. The [instance controller](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/rootless/rootless_instance.cpp#L252-L445) starts the userspace Binder, display and audio helpers. After Binder readiness it launches tawcroot with `/system/bin/init second_stage`. The [ELF parser](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/tawcroot/src/loader_elf.c) and [loader](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/tawcroot/src/loader_exec.c) map matching native load segments and the interpreter, construct a stack and auxiliary vector, and jump to the entry point. Guest ARM64 instructions execute on the phone's CPU in the app's process tree. All processes share the host kernel. There is no guest kernel, instruction translation, hypervisor, AVF/pKVM or remote display service in this path.
- **System calls.** A [seccomp filter](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/tawcroot/src/filter.c) selects calls for a [SIGSYS handler](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/tawcroot/src/handler.c). The runtime translates filesystem paths and provides guest views of identities, ownership, mounts and devices. Ordinary work reaches the host kernel with the app's permissions. Apparent guest privileges grant no host root. This design shares an app security boundary. Treat the guest as trusted code.
- **IPC.** The [Binder front end](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/tawcroot/src/binder.c) serves guest Binder, HwBinder and VndBinder operations through a [userspace daemon](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/tawcroot/binderd/binderd.c) using Unix sequenced-packet sockets, shared memfd buffers and file descriptor passing. The daemon implements driver behavior. Guest servicemanager is a separate process. A ready marker alone cannot prove a guest service is working.
- **Display and input.** In the [software path](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/docs/rootless-boot.md), ANGLE uses lavapipe. SurfaceFlinger and Waydroid's hardware composer send shared-memory Wayland buffers to `vine_wl`. The [display bridge](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/display/display_bridge.cpp) presents the shared `vinefb` frames on an Android native window. Input travels back as Wayland touch and keyboard events through the guest hardware composer's input FIFOs. Software graphics still executes native ARM64 instructions. Optional gfxstream binaries are absent from the checked APK.
- **Boot evidence.** [The generated init rule](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/src/main/cpp/rootless/rootless_prep.cpp#L142-L143) writes `/run/user/1000/boot_completed` when `sys.boot_completed=1`. The app sees that marker under `rootless/run`. A responsive launcher and touch require separate checks.

## Reproduction record

| Item | Verified result |
| --- | --- |
| Source | `yoro1836/wayondroid@99f64b19a62500f03ee3b82175fe06ebcf54299c`. [Exact source archive](https://github.com/yoro1836/wayondroid/archive/99f64b19a62500f03ee3b82175fe06ebcf54299c.zip). |
| Build | [Workflow](../.github/workflows/wayondroid-baseline.yml) with JDK 17, upstream Gradle wrapper, Android SDK and NDK. `./gradlew :app:assembleDebug --console=plain --max-workers=2`. Only script execute permissions were set. The tracked content diff was empty. |
| App | [Gradle settings](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/app/build.gradle.kts) and APK metadata agree. `com.hexadecinull.vineos.debug`, `0.1.0-alpha-debug`, minSdk 26, compileSdk and targetSdk 37. Host API 35 and guest API 33 are separate. |
| APK | 28,791,360 bytes. SHA-256 `2d86dbf805331f90bc069b5006f63c03ae9b6150619ce9e23e5f8a5cfd21dfe8` for this specific signed debug build. Rebuilds may use another ephemeral signing key. |
| Artifact checks | [CI](https://github.com/winzie-snow/OriginDroid/actions/runs/52434497385) verified the signature and native entries. The downloaded APK matched the digest. ARM64 libraries include tawcroot, binderd, vine_helper, vine_wl, vine_pulse and vine_lmkd. No QEMU library, guest image, ramdisk or optional GPU bundle was present. |
| Tests | Run `python -m unittest discover -s tests -v` at the repository root. Local ZIP fixtures and mocked ADB are separate from the [real image check](https://github.com/winzie-snow/OriginDroid/actions/runs/52435018748). None of these runs launches a guest. |

The two **Waydroid LineageOS 20** downloads were pinned from the [VANILLA system catalog](https://github.com/waydroid/OTA/blob/822ad6d4603a66c9a009e41918ebfda9e6912a86/system/lineage/waydroid_arm64_only/VANILLA.json) and [MAINLINE vendor catalog](https://github.com/waydroid/OTA/blob/822ad6d4603a66c9a009e41918ebfda9e6912a86/vendor/waydroid_arm64_only/MAINLINE.json). Both use `waydroid_arm64_only`. The pinned release also documents GAPPS. This trial uses VANILLA to keep one reproducible pair.

| File | Bytes | SHA-256 |
| --- | ---: | --- |
| [lineage-20.0-20260927-VANILLA-waydroid_arm64_only-system.zip](https://sourceforge.net/projects/waydroid/files/images/system/lineage/waydroid_arm64_only/lineage-20.0-20260927-VANILLA-waydroid_arm64_only-system.zip/download) | 733009660 | `a7806741ea8ca5be917d0c66b031d97a60abb7a95031ca5b35c40620b6273ccd` |
| [lineage-20.0-20261022-MAINLINE-waydroid_arm64_only-vendor.zip](https://sourceforge.net/projects/waydroid/files/images/vendor/waydroid_arm64_only/lineage-20.0-20261022-MAINLINE-waydroid_arm64_only-vendor.zip/download) | 77356908 | `b634f6376cd20accfa835a78381e16f076057f8ca9a538a17282f25af04b44cc` |
| `system.img` | 1633239040 | `890bb709c06c68e95f7d35809996f3142bac67db741fc824b5f8617b0f5c13dd` |
| `vendor.img` | 235610112 | `629befa189a36fc82d35723efcc00b01e01cfee08e9f3d09872c063855863ad1` |

The [independent Python helper](../tools/prepare_waydroid13.py) checks each ZIP against its pinned length and SHA-256 and checks each raw image's ext signature. The resulting ZIP uses the `.vrom` extension and stores only `manifest.json`, `system.img` and `vendor.img` at its root. The manifest declares Waydroid, Android 13 API 33, ARM64 only and the two image digests. CI produced 1,868,849,882 bytes, reopened both images and verified their hashes. The runner retained no image artifact. Android import remains a phone test.

### License boundary

Wayondroid is [GPL-3.0](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/LICENSE) and credits the original TAWC under [MIT](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/tawcroot/LICENSE.MIT). The [upstream notices](https://github.com/yoro1836/wayondroid/blob/99f64b19a62500f03ee3b82175fe06ebcf54299c/README.md#license) list Apache-2.0 and other licenses for Waydroid and LineageOS images, Apache-2.0 for Android UI dependencies and gfxstream, MIT for Mesa and GPL-2.0-or-later for legacy QEMU. The Actions artifact includes upstream license notices and a corresponding source URL. This branch contains original build automation, package preparation, diagnostics and documentation only. Obtain explicit owner approval before reusing any upstream runtime code or choosing a license for integration.
