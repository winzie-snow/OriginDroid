"""Exercise the single guest property endpoint and service-only role without Android."""
# SPDX-License-Identifier: GPL-3.0-only
from contextlib import contextmanager
import os
import select
import socket
import struct
import subprocess


def build_receiver(work):
    binary = work / "trial-receiver"
    subprocess.run(["c++", "-std=c++17", "-Wall", "-Wextra", "-Werror",
                    "-Iapp/src/main/cpp", "-xc++", "-", "-o", binary],
                   input='#include "trial_ready.h"\nint main() { return trial_ready(); }\n',
                   text=True, check=True)
    return binary


@contextmanager
def listen(binary, fs):
    endpoint = fs / "dev/socket/property_service"
    endpoint.parent.mkdir(parents=True, exist_ok=True)
    with subprocess.Popen([binary], cwd=fs, stdout=subprocess.PIPE, text=True) as p:
        try:
            assert select.select([p.stdout], [], [], 4)[0]
            assert p.stdout.readline() == "OD22_LISTEN\n"
            yield p, endpoint
        finally:
            p.kill()
            endpoint.unlink(missing_ok=True)


def check_messages(root):
    binary = build_receiver(root)
    good = struct.pack("<I32s92s", 1, b"servicemanager.ready", b"true")
    for data, expected in ((good, 0), (good[:-1], 46), (good.replace(b"true", b"nope"), 47),
                           (good.replace(b"ready", b"other"), 47), (b"\x02" + good[1:], 47)):
        with listen(binary, root) as (p, endpoint):
            with socket.socket(socket.AF_UNIX) as client:
                client.connect(str(endpoint))
                client.sendall(data)
            assert p.wait(timeout=4) == expected
            assert p.stdout.read() == (f"OD22_SET {os.getpid()} servicemanager.ready=true\n" if not expected else "")
    print("Private property socket accepted the one expected request and rejected malformed data.")


def smoke_registry(loader, fs):
    command = "/system/bin/servicemanager"
    binary = fs / command[1:]
    subprocess.run(["cc", "-Wall", "-Wextra", "-Werror", "-O2", "tests/guest_manager.c", "-o", binary],
                   check=True)
    binary.chmod(0o400)
    label = fs / "proc/thread-self/attr/current"
    label.parent.mkdir(parents=True, exist_ok=True)
    label.write_text("trial-label")
    receiver = build_receiver(fs.parent)
    opts = dict(cwd=fs, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True, env={"LD_LIBRARY_PATH": "/apex/sample/lib64:/system/lib64"})
    prefix = [loader, "-r", fs, "--host-user"]
    mode = ["--service-trial", "--"]
    for bad in (prefix + mode + [command, "extra"], prefix + mode + ["/system/bin/sha256sum"],
                prefix[:-1] + mode + [command]):
        assert subprocess.run(bad, **opts, timeout=5).returncode == 2
    with listen(receiver, fs) as (p, _):
        with subprocess.Popen(prefix + mode + [command], **opts) as server:
            try:
                out, err = server.communicate(timeout=7)
                assert server.returncode == 0 and out == "virtual-identity-ok\n", (server.returncode, err)
                assert f"OD22_MANAGER {server.pid}" in err.splitlines()
                assert p.wait(timeout=4) == 0
                assert p.stdout.read() == f"OD22_SET {server.pid} servicemanager.ready=true\n"
            finally:
                server.kill()
    # Only the guest should see this file as owned by init.
    area = fs / "dev/__properties__"
    area.write_text("fixture")
    area.chmod(0o400)
    result = subprocess.run(prefix + ["--owners", "--", command, "read"], **opts, timeout=5)
    assert result.returncode == 0 and int(result.stdout) == os.getuid(), result.stderr
    assert area.stat().st_uid == os.getuid() != 0
    print("Guest role and property peer verified. Host ownership and separate reader UID unchanged.")
