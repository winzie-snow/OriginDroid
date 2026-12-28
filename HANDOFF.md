# Project handoff

## 2026-12-29 · Android preview

The host is a Meizu Lucky 08, Android 15. The intended guest is Vivo OriginOS 5, Android 15 ARM64. Track both versions separately.

Claude supplied the Compose project as an offline ZIP. Its initial import on `feat/android-probe` at `6fb8ea5` built in [Actions](https://github.com/winzie-snow/OriginDroid/actions/runs/52342914599). The Python diagnostics suite also passed. The integrated ARM64 app at `5f90fcc` passed the [unit tests, signature and JNI checks](https://github.com/winzie-snow/OriginDroid/actions/runs/52343944598). The branch keeps the original Python tool and incorporates Claude’s handoff here.

- The app provides read-only host facts, a local file preview and metadata-only container records. Use **Device → Copy device report** for initial hardware checks. Review the report locally before sharing it.
- Integration changes replace active syscall and executable-memory probes with read-only kernel and page size checks, avoid persistent file grants, cap ZIP processing and add a removal confirmation. The JNI library is independent of the future runtime.
- Run the commands in [README](README.md). The Android workflow checks the APK signature and the ARM64 library. Unit tests use generated fixtures. The separate CI emulator has a different CPU from the phone. Keep emulator, physical device and guest results distinct.
- The phone, genuine Vivo OTA and guest startup are untested. There is no filesystem extraction, guest IPC, display, audio or app installation. The only implementation of `ContainerRuntime` is `NoRuntime`. Keep Start disabled.

## Next tasks

1. Test the ARM64 preview on the phone. Confirm the first screen, compare the report with the Python output, check the system file picker and confirm that a saved record survives process restart. Check that record removal leaves the original file intact.
2. Codex, `research/runtime` — evaluate [Wayondroid](https://github.com/yoro1836/wayondroid) independently. Record a revision, license, image requirements and dependencies before adopting code. Its documented guest is Waydroid LineageOS 20 (Android 13). First reproduce that baseline and record the first failing stage, if any. Check guest services, display, touch and shutdown.
3. Claude — extend the read-only firmware preview to inventory v2 payload partitions. Compare with the Python tool on synthetic inputs. Keep resource limits explicit. Avoid accepting arbitrary ZIPs as firmware.
4. Establish a generic ARM64 Android 15 guest before testing OriginOS. Trace init, service manager, zygote64, system_server and SurfaceFlinger. Verify guest boot completion and a responsive launcher.
5. Inventory a legitimately obtained full Vivo OTA offline. Identify dependencies on vendor services and hardware interfaces. Test OriginOS separately, including persistent data and restart.

[Droidmony](https://github.com/NarYuki/Droidmony) and [iDroid](https://github.com/tiann/iDroid) are design references. No runtime code is bundled. The wrapper JAR was verified against the official Gradle 9.8.0 checksum. Keep firmware, keys, identifying logs and device dumps out of Git. No bootloader changes or flashing.
