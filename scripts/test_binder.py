"""Native Linux smoke test with the same userspace Binder driver and guest probe."""
# SPDX-License-Identifier: GPL-3.0-only
from contextlib import contextmanager
from pathlib import Path
import secrets
import select
import subprocess
import time


@contextmanager
def driver(binary, private, *options):
    with subprocess.Popen([binary, *options, "binderfs"], cwd=private, stdin=subprocess.DEVNULL) as proc:
        try:
            for _ in range(200):
                assert proc.poll() is None
                if (private / "binderfs/ready").exists():
                    break
                time.sleep(.01)
            assert (private / "binderfs/binder").is_socket()
            yield
        finally:
            proc.kill()


def smoke_binder(engine, loader, fs):
    work = fs.parent
    binder = work / "binderd"
    probe = fs / "system/bin/origin-binder"
    private = work / "driver"
    private.mkdir()
    (fs / "dev/binderfs").mkdir(parents=True)
    (fs / "dev/binder").symlink_to("binderfs/binder")
    cc = ["cc", "-std=gnu11", "-Wall", "-Wextra", "-Werror", "-O2"]
    subprocess.run(cc + ["-I", engine / "include", engine / "binderd/binderd.c", "-o", binder], check=True)
    subprocess.run(cc + ["guest-probe/binder_probe.c", "-o", probe], check=True)
    probe.chmod(0o400)
    cmd = [loader, "-r", fs, "--host-user", "-b", str(private / "binderfs") + ":/dev/binderfs",
           "--", "/system/bin/origin-binder"]
    opts = dict(cwd=fs, env={"LD_LIBRARY_PATH": "/apex/sample/lib64:/system/lib64"},
                stdout=subprocess.PIPE, text=True, stdin=subprocess.DEVNULL)
    # Without a private endpoint the test must refuse to open Binder.
    assert subprocess.run(cmd[:4] + cmd[6:] + ["peer"], timeout=5, **opts).returncode == 11
    with driver(binder, private):
        with subprocess.Popen(cmd + ["peer"], **opts) as server:
            try:
                assert select.select([server.stdout], [], [], 8)[0]
                assert server.stdout.readline().strip() == "OD20_READY", server.poll()
                nonce = secrets.token_hex(16)
                client = subprocess.run(cmd + ["client", nonce], check=True, timeout=10, **opts)
                assert client.stdout == "OD20_REPLY " + nonce[::-1] + "\n"
                assert server.wait(timeout=5) == 0
                assert server.stdout.read() == "OD20_REPLIED\n"
            finally:
                server.kill()
    # No Android manager is present. A ready driver must never pass this check.
    empty = work / "empty"
    empty.mkdir()
    with driver(binder, empty):
        cmd[5] = str(empty / "binderfs") + ":/dev/binderfs"
        result = subprocess.run(cmd + ["manager"], timeout=12, **opts)
        assert result.returncode == 30 and not result.stdout, result.returncode
    print("Linux private Binder challenge passed. Missing socket and absent manager rejected.")
