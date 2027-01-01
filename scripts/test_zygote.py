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
    assert not check("unused", 60, ["--eager-preload", "extra"]).stdout
    assert not check("unused", 60, ["--start-system-server"]).stdout
    assert not check("unused", 61, CLASSPATH="/foreign.jar").stdout
    assert not check("unused", 62, ANDROID_SOCKET_zygote="5").stdout
    assert not check("unused", 63, ANDROID_SOCKET_usap_pool_primary="5").stdout
    preload = ["--eager-preload"]
    assert "OD31_CHILD" not in check("unused", 69, preload).stdout
    for path in ("system/framework/framework-res.apk", "system/etc/preloaded-classes"):
        data = fs / path
        data.parent.mkdir(parents=True, exist_ok=True)
        data.write_bytes(b"fixture")
        data.chmod(0o400)
    for mode, code in [("no-read", 70), ("no-close", 70), ("no-apk", 71)]:
        r = check("eager-" + mode, code, preload)
        assert "OD35_RESOURCES" in r.stderr and "OD35_RESOURCES" not in r.stdout, r
        assert "OD31_PRIMARY" not in r.stdout and "OD31_STABLE" not in r.stdout, r
    for eager in (False, True):
        args = ["--eager-preload"] if eager else []
        prefix = ["OD31_BOUND"] + (["OD35_EAGER"] if eager else []) + ["OD31_CHILD"]
        for mode, code in [("idle", 65), ("reversed", 66), ("single", 65), ("short", 65), ("both", 0)]:
            r = check(("eager-" if eager else "") + mode, code, args)
            assert "OD31_REAPED" in r.stderr and "OD35_EAGER" in r.stderr, r
            assert r.stdout.splitlines()[:len(prefix)] == prefix, r
            assert r.stdout.count("OD35_EAGER") == int(eager), r
            if code:
                assert "OD31_REAPED" not in r.stdout and "OD31_STABLE" not in r.stdout, r
            else:
                inputs = ["OD35_CLASSES", "OD35_RESOURCES"] if eager else []
                assert r.stdout.splitlines() == prefix + inputs + [
                    "OD31_PRIMARY", "OD31_POOL", "OD31_STABLE", "OD31_REAPED"], r
    server.chmod(0o400)
    assert "OD31_EXIT 126" in check("unused", 65).stdout
    print("Linux Zygote supervisor checked lazy and eager arguments, both listeners, early exits and cleanup.")
