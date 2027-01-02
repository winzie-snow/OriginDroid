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


def smoke_graphics(root):
    """Run the actual lookup with disposable host libraries. No Android or GPU."""
    folder = root / "graphics"
    folder.mkdir()
    probe = folder / "probe"
    library = folder / "libandroid.so"
    cc = ["cc", "-std=gnu11", "-Wall", "-Wextra", "-Werror", "-O2"]
    subprocess.run(cc + ["guest-probe/binder_probe.c", "-ldl", "-o", probe], check=True)
    symbols = ["AHardwareBuffer_fromHardwareBuffer", "AHardwareBuffer_toHardwareBuffer",
               "ANativeWindow_fromSurface"]

    def run(*args):
        return subprocess.run([probe, "check-graphics", *args], timeout=5, capture_output=True,
                              text=True, env={"LD_LIBRARY_PATH": str(folder)})

    # A malformed ELF ensures dlopen fails even if a host library is installed.
    library.write_bytes(b"invalid ELF")
    failed = run()
    assert failed.returncode == 40 and not failed.stdout and "open failed" in failed.stderr
    for missing in [*symbols, None]:
        # Calling any of the functions would crash the fixture.
        code = "".join(f"void {s}(void) {{ __builtin_trap(); }}\n" for s in symbols if s != missing)
        subprocess.run(cc + ["-shared", "-fPIC", "-x", "c", "-", "-o", library],
                       input=code, text=True, check=True)
        result = run()
        if missing:
            assert result.returncode == 41 + symbols.index(missing) and missing in result.stderr
            assert not result.stdout
        else:
            assert result.returncode == 0 and result.stdout == "OD28_GRAPHICS\n"
    assert run(str(library)).returncode == 10
    print("Graphics dlopen, three missing exports and lookup-only success passed on synthetic libraries.")


def smoke_art_plugin(root):
    """Use real dlopen and dependencies. No ART initialization or ADB connection."""
    folder = root / "art-plugin"
    folder.mkdir()
    probe = folder / "probe"
    plugin = folder / "libadbconnection.so"
    client = folder / "libadbconnection_client.so"
    cc = ["cc", "-std=gnu11", "-Wall", "-Wextra", "-Werror", "-O2"]
    subprocess.run(cc + ["guest-probe/binder_probe.c", "-ldl", "-o", probe], check=True)

    def build(path, exports, link=False):
        # Any call to the exported entry points would crash the process.
        code = "".join(f"void {s}(void) {{ __builtin_trap(); }}\n" for s in exports)
        libs = ["-Wl,--no-as-needed", "-L", folder, "-ladbconnection_client"] if link else []
        subprocess.run(cc + ["-shared", "-fPIC", "-x", "c", "-", "-o", path] + libs,
                       input=code, text=True, check=True)

    def check(status, *args):
        result = subprocess.run([probe, "check-art-plugin", *args], capture_output=True,
                                text=True, env={"LD_LIBRARY_PATH": str(folder)}, timeout=5)
        assert result.returncode == status, result
        assert result.stdout == ("" if status else f"OD32_PLUGIN {plugin}\nOD32_CLIENT {client}\n")
        return result.stderr

    symbols = ["ArtPlugin_Initialize", "ArtPlugin_Deinitialize"]
    build(client, ["adbconnection_client_new"])
    build(plugin, symbols, link=True)
    client.unlink()
    assert client.name in check(48)
    build(client, ["unrelated"])
    check(50)
    build(client, ["adbconnection_client_new"])
    for symbol in symbols:
        build(plugin, [symbol], link=True)
        check(49)
    build(plugin, symbols)  # A client on disk alone cannot pass.
    check(50)
    build(plugin, symbols + ["adbconnection_client_new"])
    check(50)
    build(plugin, symbols, link=True)
    check(0)
    check(10, str(plugin))
    print("ART plugin lookup passed with a synthetic dependency, missing client and bad exports.")


def smoke_platform_jni(root, mode, name, marker, require_jni):
    """Only synthetic Linux shared objects. No JNI exports may be called."""
    folder = root / mode
    folder.mkdir()
    probe = folder / "probe"
    library = folder / name
    dependency = folder / "libfixturedep.so"
    cc = ["cc", "-std=gnu11", "-Wall", "-Wextra", "-Werror", "-O2"]
    subprocess.run(cc + ["guest-probe/binder_probe.c", "-ldl", "-o", probe], check=True)

    def build(path, jni=False, needs=None):
        export = "JNI_OnLoad" if jni else "unrelated"
        # Calling the entry point would trap. Only its defining file matters.
        code = f"void {export}(void) {{ __builtin_trap(); }}\n"
        flags = ["-Wl,--no-as-needed", "-x", "none", needs] if needs else []
        subprocess.run(cc + ["-shared", "-fPIC", "-x", "c", "-", "-o", path] + flags,
                       input=code, text=True, check=True)

    def check(status, kind="", *args):
        result = subprocess.run([probe, mode, *args], capture_output=True,
                                text=True, env={"LD_LIBRARY_PATH": str(folder)}, timeout=5)
        assert result.returncode == status, result
        assert result.stdout == ("" if status else f"{marker} {kind} {library}\n"), result
        return result.stderr

    library.write_bytes(b"invalid ELF")
    assert "dlopen failed" in check(51)
    build(dependency)
    build(library, needs=dependency)
    check(53 if require_jni else 0, "OPEN")
    build(dependency, jni=True)
    check(53)  # A dependency supplies JNI_OnLoad, the requested file does not.
    build(library, jni=True, needs=dependency)
    check(0, "JNI")
    check(10, "", str(library))
    dependency.unlink()
    assert dependency.name in check(51)
    other = folder / "other" / library.name
    other.parent.mkdir()
    build(other)
    build(library, jni=True, needs=other)
    check(52)
    print(name, "lookup passed with synthetic libraries, missing dependency, duplicate and foreign JNI checks.")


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
    subprocess.run(cc + ["guest-probe/binder_probe.c", "-ldl", "-o", probe], check=True)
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
