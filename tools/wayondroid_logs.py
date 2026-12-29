#!/usr/bin/env python3
"""Collect Wayondroid debug app evidence with Python 3.10+ and Android platform-tools.

By default, read files over USB. --zygote requests the guest's own crash and
startup logs through Wayondroid's debug interface. Never read host logcat.
Review the local file before sharing. No output is uploaded.
"""
import argparse
from datetime import datetime, timezone
from ipaddress import ip_address
from pathlib import Path
import re
import subprocess
import sys

PACKAGE = "com.hexadecinull.vineos.debug"
ADB_TARGET = ("-d",)
UUID = re.compile(r"\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\b", re.I)
FILES = (
    "logs/prepare.log", "logs/binderd.log", "logs/init.log", "rootfs/dev/kmsg",
    "logs/vine_wl.log", "logs/vine_pulse.log",
)


def loopback(port):
    if not re.fullmatch(r"[0-9]{1,5}", port) or not 1 <= int(port) <= 65535:
        raise ValueError("Enter only the port number from Wireless debugging.")
    return "127.0.0.1:" + port


def phone_endpoint(*, pairing):
    """Accept the phone's printed address, but only ever connect to this phone."""
    if pairing:
        print("1/3  Open 'Pair with device'. Look BELOW the six-digit code.")
        print("Already paired? Press Enter to skip to step 3.")
        prompt = "Popup IP address & Port (or port alone): "
    else:
        print("3/3  Return to the main Wireless debugging page.")
        prompt = "Main page IP address & Port (or port alone): "
    while True:
        value = input(prompt).strip()
        if not value and pairing:
            return None
        if re.fullmatch(r"[0-9]{6}", value):
            print("That looks like a pairing code. Only enter it when ADB asks for the code.")
            continue
        host, sep, port = value.rpartition(":")
        try:
            if sep:
                host = host.strip()
                if host.startswith("[") and host.endswith("]"):
                    host = host[1:-1]
                elif ":" in host:
                    raise ValueError
                ip_address(host)
            return loopback(port.strip())
        except ValueError:
            print("Include the numbers after the colon, e.g. 192.0.2.1:43210 or 43210.")


def connect_phone():
    """Termux only. Let ADB handle the pairing code directly."""
    print("Use split screen with Android's Wireless debugging settings on this phone.")
    while True:
        endpoint = phone_endpoint(pairing=True)
        if endpoint is None:
            break
        print("2/3  Enter the six-digit code in ADB. Keep it private.", flush=True)
        try:
            subprocess.run(["adb", "pair", endpoint], check=True)
            break
        except subprocess.CalledProcessError:
            print("Pairing failed. Reopen the popup for a fresh address and code.")
    target = phone_endpoint(pairing=False)
    subprocess.run(["adb", "connect", target], check=True, timeout=20)
    return ("-s", target)


def shell(*args):
    result = subprocess.run(
        ["adb", *ADB_TARGET, "shell", "-T", *args],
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


def instance_id(selected):
    shell_uid = shell("/system/bin/id", "-u")
    if shell_uid == "0":
        # ADB's identity is independent of the rootless guest. Never change
        # the daemon or request app access from a privileged session.
        target = "adb " + " ".join(ADB_TARGET)
        retry = ("Press Enter at the pairing prompt and use the current main-page port."
                 if ADB_TARGET[0] == "-s" else "Reconnect USB if necessary.")
        raise RuntimeError(
            "ADB shell is root (UID 0). No app data was read.\n"
            f"To restart ADB without root, run {target} unroot\n"
            f"{retry} Retry only with a standard ADB shell (UID 2000).")
    if shell_uid != "2000":
        observed = "UID " + shell_uid if re.fullmatch(r"[0-9]{1,10}", shell_uid) else "unexpected output"
        raise RuntimeError(f"Expected ADB shell UID 2000, got {observed}. No app data was read.")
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
    return selected


def collect(selected=None):
    root = "files/instances/" + instance_id(selected) + "/rootless/"
    lines = ["Wayondroid 99f64b1 • ADB snapshot • " + datetime.now(timezone.utc).isoformat(),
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


def arm64_helper():
    # Only accept the installed debug package's base APK directory on this phone.
    pattern = r"package:(/data/app/(?:~~[\w=-]+/)?" + re.escape(PACKAGE) + r"-[\w=-]+)/base\.apk"
    for entry in shell("pm", "path", PACKAGE).splitlines():
        match = re.fullmatch(pattern, entry, re.ASCII)
        if match:
            return match[1] + "/lib/arm64/libvine_helper.so"
    raise RuntimeError("Could not locate the installed Wayondroid debug helper.")


def guest_logs(helper, selected, crash):
    # Only ask the existing helper to read logcat, even while the guest is booting.
    buffers = ("-b", "crash", "-t", "250") if crash else ("-b", "main", "-b", "system", "-t", "2000")
    result = app(helper, "--send", "files/rootless.sock", "exec", selected, "8000",
                 "/system/bin/logcat", "-d", "-v", "threadtime", *buffers)
    status, _, body = result.partition("\n")
    if status != "exit=0":
        raise RuntimeError("Guest logcat did not finish successfully.")
    return body.splitlines()


FAULT = re.compile(
    r"abort message|check failed|fatal signal|SIGABRT|JNI DETECTED ERROR|fatal exception|"
    r"could not create (?:the )?(?:java )?VM|failed to create (?:the )?(?:java )?VM|"
    r"runtime aborting|cannot link executable|failed to initialize|assertion .* failed|"
    r"command line: .*zygote|>>> (?:zygote|.*app_process)|\bF\s+(?:art|zygote(?:64)?|libc|AndroidRuntime)\b", re.I)
RELATED = re.compile(r"zygote|app_process|AndroidRuntime|libart\.so|dex2oat|libandroid_runtime\.so", re.I)
CAUSE = re.compile(r"abort message|check failed|JNI DETECTED ERROR|fatal signal|SIGABRT|cannot link executable", re.I)


def crash_lines(entries):
    """Keep likely abort messages even if followed by a long ART thread dump."""
    hits = [i for i, s in enumerate(entries) if FAULT.search(s)]
    related = [i for i, s in enumerate(entries) if RELATED.search(s)]
    causes = [i for i in hits if CAUSE.search(entries[i])]
    keep = set(hits[-15:] + related[-10:] + causes[-10:])
    for index in (causes or hits)[-3:]:
        pid = re.match(r"^\S+\s+\S+\s+(\d+)\s", entries[index])
        if pid:
            keep.update(i for i in range(max(0, index - 8), index)
                        if entries[i].split()[2:3] == [pid[1]])
    return [entries[i] for i in sorted(keep)]


def saved_crash(root):
    """Extract only crash identities, reasons and early frames from recent reports."""
    folder = root + "data/tombstones/"
    try:
        names = app("ls", "-1t", folder).splitlines()
    except RuntimeError:
        return []
    files = [n for n in names if re.fullmatch(r"tombstone_[0-9]{2,3}", n)]
    for name in files[:5]:
        try:
            header = app("head", "-c", "16384", folder + name)
        except RuntimeError:
            continue
        if not re.search(r"^(?:Cmdline:|pid:).*\b(?:zygote(?:64)?|app_process(?:64)?)\b", header, re.M):
            continue
        return [s for s in header.splitlines()
                if s.startswith(("Timestamp:", "Cmdline:", "pid:", "signal ", "Abort message:"))
                or re.match(r"^\s*#0[0-7] pc ", s)]
    return []


def zygote_report(selected=None):
    selected = instance_id(selected)
    root = "files/instances/" + selected + "/rootless/"
    report = ["Wayondroid 99f64b1 | " + datetime.now(timezone.utc).isoformat()]
    try:
        helper = arm64_helper()
        for crash in (True, False):
            report.append("--- Guest " + ("crash" if crash else "main/system"))
            try:
                entries = guest_logs(helper, selected, crash)
            except (RuntimeError, subprocess.TimeoutExpired):
                report.append("Unavailable. Capture while the guest logo is visible.")
                continue
            report.extend(crash_lines(entries) or ["No matching lines in this sample."])
    except RuntimeError as error:
        report.append(str(error))
    report.append("--- Saved guest crash (may be from an earlier attempt)")
    report.extend(saved_crash(root) or ["No matching text tombstone available."])
    try:
        kmsg = app("tail", "-c", "65536", root + "rootfs/dev/kmsg").replace("\0", "\n")
        events = [s for s in kmsg.splitlines()
                  if re.search(r"service 'zygote(?:64)?'.*(?:received signal|exited)", s, re.I)]
        if events:
            report.extend(["--- Recent init events", *events[-4:]])
    except RuntimeError:
        pass
    return clean("\n".join(s[:800] for s in report)) + "\n"


def main():
    global ADB_TARGET
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--instance", help="Only needed when multiple instances exist")
    parser.add_argument("--zygote", action="store_true", help="Read filtered guest startup and crash evidence")
    parser.add_argument("--phone", action="store_true", help="Use Termux and this phone's Wireless debugging")
    args = parser.parse_args()
    if args.phone:
        ADB_TARGET = connect_phone()
    body = zygote_report(args.instance) if args.zygote else collect(args.instance)
    if args.zygote:
        print(body)
    out = Path("phone-output")
    out.mkdir(exist_ok=True)
    path = out / datetime.now(timezone.utc).strftime("boot-%Y%m%dT%H%M%S%fZ.log")
    with path.open("x", encoding="utf-8") as f:
        f.write(body)
    print(f"Saved {path}. Review for private data before sharing any excerpts.")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit("\nCapture cancelled.")
    except (OSError, ValueError, RuntimeError, EOFError, subprocess.SubprocessError) as error:
        sys.exit(f"Capture stopped: {error}")
