# OriginDroid

Research goal: run OriginOS 5 (Android 15, API 35, ARM64) inside a normal Android app on a Meizu Lucky 08 without root or flashing.

**Current status** — A read-only Python diagnostic. No guest runtime, APK, firmware extraction or confirmed boot yet. Only synthetic payloads have been tested.

## Quick start

Use Python 3.10+ with the standard library. In Termux install Python with `pkg install python`. From the repository root run

```sh
python OriginDroid.py
python OriginDroid.py /path/to/update.zip
python -m unittest discover -s tests -v
```

The optional input is a local A/B OTA ZIP containing one payload.bin or a raw v2 payload. The tool reads the manifest and selected Android metadata. An API match does not establish the OriginOS edition, image integrity, hardware compatibility or bootability. Keep device reports local.

## Development

Start with [the project handoff](HANDOFF.md). Use a separate branch for each task and include the tests run in the pull request. GitHub Actions runs synthetic tests without firmware. No external runtime code is bundled.
