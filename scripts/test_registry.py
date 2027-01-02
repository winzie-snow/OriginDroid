"""Exercise the single guest property endpoint and service-only role without Android."""
# SPDX-License-Identifier: GPL-3.0-only
from contextlib import contextmanager
import os
import select
import socket
import struct
import secrets
from test_binder import driver
import subprocess


def build_policy(work):
    binary = work / "trial-policy"
    subprocess.run(["c++", "-std=c++17", "-Wall", "-Wextra", "-Werror", "-Iapp/src/main/cpp",
                    "tests/registry_policy.cpp", "-o", binary], check=True)
    subprocess.run([binary], check=True)
    return binary


@contextmanager
def policy_server(binary, fs):
    path = fs / "sys/fs/selinux/access"
    with subprocess.Popen([binary, "serve"], cwd=fs, stdout=subprocess.PIPE, text=True) as p:
        try:
            assert select.select([p.stdout], [], [], 4)[0]
            assert p.stdout.readline() == "OD23_POLICY\n", p.poll()
            yield p, path
        finally:
            p.kill()
            path.unlink(missing_ok=True)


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
    subprocess.run(["cc", "-Wall", "-Wextra", "-Werror", "-O2", "tests/guest_manager.c", "-ldl", "-o", binary],
                   check=True)
    binary.chmod(0o400)
    label = fs / "proc/thread-self/attr/current"
    label.parent.mkdir(parents=True, exist_ok=True)
    label.write_text("u:r:fixture:s0")
    label.chmod(0o400)
    policy = fs / "sys/fs/selinux"
    policy.mkdir(parents=True)
    (policy / "status").write_bytes(struct.pack("<5I", 1, 0, 1, 1, 1).ljust(4096, b"\0"))
    (policy / "enforce").write_text("1")
    helper = build_policy(fs.parent)
    # A same-UID process without the private manager identity must fail.
    with policy_server(helper, fs) as (worker, path):
        with socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET) as client:
            client.connect(str(path))
            assert worker.wait(timeout=4) == 54 and not worker.stdout.read()
    # Also verify an explicit negative response over the wire.
    own = fs / "proc" / str(os.getpid())
    own.symlink_to("thread-self")
    try:
        with policy_server(helper, fs) as (worker, path):
            with socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET) as client:
                client.settimeout(4)
                client.connect(str(path))
                client.sendall(b"u:r:origindroid_reader:s0 u:object_r:service_manager_service:s0 1 1")
                assert client.recv(80) == b"0 ffffffff 0 ffffffff 1 0"
                assert worker.wait(timeout=4) == 57
                assert worker.stdout.read() == f"OD23_AV {os.getpid()} DENIED\nOD29_REJECT READER_ADD\n"
        # The table never changes the initial manager or client checks.
        table = fs / "framework-linkerconfig/other-services"
        table.parent.mkdir(exist_ok=True)
        table.write_text("u:object_r:activity_service:s0\n")
        table.chmod(0o400)
        with policy_server(helper, fs) as (worker, path):
            with socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET) as client:
                client.settimeout(4)
                client.connect(str(path))
                client.sendall(b"u:r:origindroid_reader:s0 u:object_r:activity_service:s0 1 2")
                assert client.recv(80) == b"0 ffffffff 0 ffffffff 1 0"
                assert worker.wait(timeout=4) == 57
                assert worker.stdout.read() == f"OD23_AV {os.getpid()} DENIED\nOD29_REJECT READER_FIND\n"
    finally:
        own.unlink()
    receiver = build_receiver(fs.parent)
    opts = dict(cwd=fs, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True, env={"LD_LIBRARY_PATH": "/apex/sample/lib64:/system/lib64"})
    prefix = [loader, "-r", fs, "--host-user"]
    mode = ["--service-trial", "--"]
    for bad in (prefix + mode + [command, "extra"], prefix + mode + ["/system/bin/sha256sum"],
                prefix[:-1] + mode + [command]):
        assert subprocess.run(bad, **opts, timeout=5).returncode == 2
    channel = fs.parent / "policy-driver"
    channel.mkdir()
    routed = prefix + ["-b", str(channel / "binderfs") + ":/dev/binderfs"]
    with driver(fs.parent / "binderd", channel, "--secctx", "u:r:origindroid_reader:s0"), \
         policy_server(helper, fs) as (worker, _), listen(receiver, fs) as (p, _):
        with subprocess.Popen(routed + mode + [command], **opts) as server:
            try:
                assert select.select([server.stdout], [], [], 6)[0]
                if server.stdout.readline() != "waiting-for-client\n":
                    server.kill()
                    raise AssertionError(server.stderr.read())
                nonce = secrets.token_hex(16)
                c = subprocess.run(routed + ["--", "/system/bin/origin-binder", "client", nonce],
                                   **opts, timeout=8)
                out, err = server.communicate(timeout=7)
                assert server.returncode == 0 and out == "virtual-identity-ok\n", (server.returncode, err)
                assert c.returncode == 0 and c.stdout == f"OD20_REPLY {nonce[::-1]}\n", c.stderr
                assert f"OD22_MANAGER {server.pid}" in err.splitlines()
                assert p.wait(timeout=4) == 0
                assert p.stdout.read() == f"OD22_SET {server.pid} servicemanager.ready=true\n"
                assert worker.poll() is None
                worker.kill()
                assert worker.stdout.read() == "".join(
                    f"OD23_AV {server.pid} {op}\n" for op in ("ADD", "LIST", "FIND", "DENY_FIND 1", "FIND"))
            finally:
                server.kill()
    print("Private registry transport, reader identity, zero-bit denial and subsequent manager find verified.")
    # Only the guest should see this file as owned by init.
    area = fs / "dev/__properties__"
    area.write_text("fixture")
    area.chmod(0o400)
    result = subprocess.run(prefix + ["--owners", "--", command, "read"], **opts, timeout=5)
    assert result.returncode == 0 and int(result.stdout) == os.getuid(), result.stderr
    assert area.stat().st_uid == os.getuid() != 0
    print("Guest role and property peer verified. Host ownership and separate reader UID unchanged.")
