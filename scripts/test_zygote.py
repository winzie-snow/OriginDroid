"""Test the guest supervisor with native Linux fixtures under the pinned loader."""
# SPDX-License-Identifier: GPL-3.0-only
import subprocess


def build_zygote(root):
    cc = ["cc", "-std=gnu11", "-Wall", "-Wextra", "-Werror", "-O2", "-fPIE", "-pie"]
    probe = root / "origin-zygote"
    server = root / "app_process64"
    subprocess.run(cc + ["guest-probe/zygote_probe.c", "-o", probe], check=True)
    subprocess.run(cc + ["tests/zygote_server.c", "-o", server], check=True)
    # A direct launch lacks the loader's virtual PID 1 and must fail.
    assert subprocess.run([probe], timeout=3).returncode == 60
    return probe, server


def smoke_zygote(loader, fs):
    probe, server = build_zygote(fs / "system/bin")
    probe.chmod(0o400)
    server.chmod(0o500)
    sockets = fs / "dev/socket"
    sockets.mkdir(parents=True, exist_ok=True)
    command = [loader, "-r", fs, "--init", "--owners", "--", "/system/bin/origin-zygote"]
    env = {"LD_LIBRARY_PATH": "/apex/sample/lib64:/system/lib64",
           "BOOTCLASSPATH": "/system/framework/fixture.jar"}

    def check(mode, code, args=(), **extra):
        r = subprocess.run(command + list(args), cwd=fs, timeout=10, capture_output=True,
                           text=True, env=dict(env, FIXTURE=mode, **extra))
        assert r.returncode == code, (mode, r.returncode, r.stdout, r.stderr)
        assert not any((sockets / name).exists() for name in ("zygote", "usap_pool_primary"))
        return r

    assert not check("unused", 60, ["extra"]).stdout
    assert not check("unused", 61, CLASSPATH="/foreign.jar").stdout
    assert not check("unused", 62, ANDROID_SOCKET_zygote="5").stdout
    assert not check("unused", 63, ANDROID_SOCKET_usap_pool_primary="5").stdout
    for mode, code in [("idle", 65), ("reversed", 66), ("single", 65), ("short", 65), ("both", 0)]:
        r = check(mode, code)
        assert "OD31_REAPED" in r.stderr, r
        if code:
            assert "OD31_REAPED" not in r.stdout and "OD31_STABLE" not in r.stdout, r
        else:
            assert r.stdout.splitlines() == ["OD31_BOUND", "OD31_CHILD", "OD31_PRIMARY",
                                            "OD31_POOL", "OD31_STABLE", "OD31_REAPED"], r
    server.chmod(0o400)
    assert "OD31_EXIT 126" in check("unused", 65).stdout
    print("Linux Zygote supervisor confirmed both private listens, rejected early exits and reaped its child.")
