#!/usr/bin/env python3
"""Collect only Wayondroid's own boot evidence via a USB debug connection.

No UI changes, guest commands, host logcat, or changes to device settings.
Run on a computer with Python 3.10+ and ADB. Review the local file before sharing.
"""
import argparse
from datetime import datetime, timezone
from pathlib import Path
import re
import subprocess
import sys

PACKAGE = "com.hexadecinull.vineos.debug"
UUID = re.compile(r"\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\b", re.I)
FILES = (
    "logs/prepare.log", "logs/binderd.log", "logs/init.log", "rootfs/dev/kmsg",
    "logs/vine_wl.log", "logs/vine_pulse.log",
)


def shell(*args):
    result = subprocess.run(
        ["adb", "-d", "shell", "-T", *args],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15,
    )
    if result.returncode:
        raise RuntimeError(result.stderr.decode(errors="replace").strip() or "ADB command failed")
    return result.stdout.decode(errors="replace").strip()


def app(*args):
    return shell("run-as", PACKAGE, *args)


def clean(text):
    text = UUID.sub("[instance]", text)
    text = re.sub(r"[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}", "[email]", text)
    text = re.sub(r"\b(?:\d{1,3}\.){3}\d{1,3}\b", "[ip]", text)
    return "".join(c for c in text if c.isprintable() or c in "\t\n")


def collect(selected=None):
    if shell("id", "-u") != "2000":
        raise RuntimeError("Expected the standard Android shell identity. Stopping.")
    uid = app("id", "-u")
    if not uid.isdigit() or int(uid) % 100000 < 10000:
        raise RuntimeError("Expected an ordinary app identity. Stopping.")
    ids = [s for s in app("ls", "-1", "files/instances").splitlines() if UUID.fullmatch(s)]
    if selected is None and len(ids) == 1:
        selected = ids[0]
    if selected not in ids:
        raise ValueError("Choose --instance UUID from these local IDs: " + ", ".join(ids))
    folder = "files/instances/" + selected + "/"
    if "ramdisk.img" in app("ls", "-1", folder).splitlines():
        raise ValueError("This instance has a ramdisk. Do not launch it for this test.")
    root = folder + "rootless/"
    lines = ["Wayondroid 99f64b1 • USB snapshot • " + datetime.now(timezone.utc).isoformat(),
             "Review before sharing. Files may contain lines from an earlier run."]
    for marker in ("binderfs/ready", "run/boot_completed"):
        try:
            app("ls", "-d", root + marker)
            lines.append(marker + " present")
        except RuntimeError:
            lines.append(marker + " missing or unreadable")
    for name in FILES:
        lines.append("\n--- " + name)
        try:
            text = app("tail", "-c", "32768", root + name)
            lines.append(clean(text) or "(empty)")
        except RuntimeError:
            lines.append("(missing or unreadable)")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--instance", help="Only needed when multiple instances exist")
    args = parser.parse_args()
    body = collect(args.instance)
    out = Path("phone-output")
    out.mkdir(exist_ok=True)
    path = out / datetime.now(timezone.utc).strftime("boot-%Y%m%dT%H%M%S%fZ.log")
    with path.open("x", encoding="utf-8") as f:
        f.write(body)
    print(f"Saved {path}. Review for private data before sharing any excerpts.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired) as error:
        sys.exit(f"Capture stopped: {error}")
