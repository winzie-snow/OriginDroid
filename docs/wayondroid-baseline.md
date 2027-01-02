# PR #2 research and phone evidence

This record covers the **unchanged, separate Wayondroid test** that preceded integration. Its app ID, signing key and build settings apply only to that earlier test. For the single OriginDroid app use the [current test steps](../README.md#try-it-on-the-phone).

The original [research notes](https://github.com/winzie-snow/OriginDroid/blob/56bee17fe15230e8854252753157eca5d7305c46/docs/wayondroid.md) and [handoff](https://github.com/winzie-snow/OriginDroid/blob/56bee17fe15230e8854252753157eca5d7305c46/HANDOFF.md) are preserved at the tested research branch revision. The old diagnostic helper stopped because the host debug shell reported UID 0. It never collected the guest crash. The integrated app reads the guest logs directly.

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

[Upstream source at the exact build revision](https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c) describes a successful boot on a different host. The conclusion here is based on the implementation. This test runs inside Wayondroid's own Android app UID. The current branch links the rootless components directly into OriginDroid.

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
| Build | [Workflow](https://github.com/winzie-snow/OriginDroid/blob/56bee17fe15230e8854252753157eca5d7305c46/.github/workflows/wayondroid-baseline.yml) with JDK 17, upstream Gradle wrapper, Android SDK and NDK. `./gradlew :app:assembleDebug --console=plain --max-workers=2`. Only script execute permissions were set. The tracked content diff was empty. |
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

The [independent Python helper](https://github.com/winzie-snow/OriginDroid/blob/56bee17fe15230e8854252753157eca5d7305c46/tools/prepare_waydroid13.py) checks each ZIP against its pinned length and SHA-256 and checks each raw image's ext signature. The resulting ZIP uses the `.vrom` extension and stores only `manifest.json`, `system.img` and `vendor.img` at its root. The manifest declares Waydroid, Android 13 API 33, ARM64 only and the two image digests. CI produced 1,868,849,882 bytes, reopened both images and verified their hashes. The runner retained no image artifact. Android import remains a phone test.

### Licensing decision

The owner approved integrating the native rootless path under GPL version 3. See [NOTICE.md](../NOTICE.md) and [the TAWC MIT notice](../notices/TAWC-MIT.txt). The unchanged APK retained legacy code. OriginDroid uses its own entry point and compiles only the selected runtime components. The upstream guest images remain separately obtained inputs.
