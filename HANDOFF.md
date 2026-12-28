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
