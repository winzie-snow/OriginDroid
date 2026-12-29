# Native Android 13 baseline · 2026-12-29

**Next step is to capture [live boot diagnostics](docs/wayondroid.md#if-the-lineageos-logo-stays-on-screen).** [PR #1](https://github.com/winzie-snow/OriginDroid/pull/1) stays separate and unmerged for the owner's preview tests. Keep OriginDroid Start disabled. Its saved ZIP record is metadata only.

- `research/runtime` builds [Wayondroid at 99f64b1](https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c) unchanged as a separate debug app. Only the ARM64-only Waydroid guest without a ramdisk qualifies. Use the rootless helper and software rendering. Reject any root or emulation path. No third-party runtime code has been imported. Ask the owner before reusing GPL-3.0 code.
- [Build and signature checks](https://github.com/winzie-snow/OriginDroid/actions/runs/52434497385) passed. [Image preparation](https://github.com/winzie-snow/OriginDroid/actions/runs/52435018748) verified both real LineageOS 20 ZIPs and the locally packaged images. The other tests use synthetic input or mocked ADB. No guest ran in CI or an emulator.
- On the Lucky 08 (Android 15, API 35, ARM64, 4 KiB pages), the owner reported a stall and showed a LineageOS boot animation frame. This confirms visible guest output. Boot completion, launcher and touch remain unverified. **First failing stage remains unknown.** Capture the engine, state, elapsed time, any error and the latest guest log lines before a retry. Address one confirmed blocker at a time.
- Require a real Android 13 boot, visible launcher, working touch and clean stop before planning generic Android 15. Defer all OriginOS work until that later milestone. Keep firmware, keys and raw logs private.

# Project handoff

The only working component is OriginDroid.py. The Android host probe needs real-device validation. The guest target is OriginOS 5, and the host is Android 15. Track these versions separately.

## Next work in parallel

- Claude, branch feat/android-probe — build a minimal Android Studio app with a read-only device summary using Build.VERSION.SDK_INT, Build.SUPPORTED_64_BIT_ABIS and Os.sysconf. Show page size and available app storage. Test on API 35. No broad storage permission. Document build commands and actual device results.
- Codex, branch research/runtime — evaluate [Wayondroid](https://github.com/yoro1836/wayondroid) as a baseline. Record the revision, license, image requirements and Android 13 assumptions before adopting code. Reproduce its supported guest on the target phone and record the first failing stage if blocked.

## Integration checkpoints

1. Establish a repeatable baseline with guest services, visible display, touch and clean shutdown. Record host SDK, ABI, kernel, guest build and redacted evidence.
2. Test a generic Android 15 ARM64 guest. Trace init, servicemanager, zygote64, system_server and SurfaceFlinger. Verify guest boot completion and a responsive launcher.
3. Inventory a legally obtained full Vivo OTA offline. Compare product, system_ext, vendor interfaces, framework dependencies and required hardware services against the baseline. A stock vendor image may require unavailable hardware.
4. Test OriginOS separately. Verify launcher input, persistent data and restart before declaring success.

Keep firmware, keys, identifying logs and device dumps out of Git. No bootloader changes or flashing. Update this document with the commit, reproduction steps, results and next blocker after each milestone.
