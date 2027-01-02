"""Exercise upstream software frames and input on a Linux host. No Android guest runs."""
from pathlib import Path
import hashlib
import platform
import shutil
import subprocess
import sys
import tempfile
from native_tools import stage
from test_binder import smoke_art_plugin, smoke_binder, smoke_graphics, smoke_platform_jni
from test_zygote import build_zygote, smoke_zygote
from test_registry import build_policy, build_receiver, check_messages, smoke_registry

source = Path(sys.argv[1] if len(sys.argv) > 1 else "third_party/wayondroid")
display = source / "app/src/main/cpp/display"
wayland = display / "wayland"
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    # The unused native logging header includes android/log.h on every platform.
    (root / "android").mkdir()
    (root / "android/log.h").touch()
    binary = root / "check"
    subprocess.run([
        "c++", "-std=c++17", "-O2", "-I", root, "-I", display, "-I", source / "rom/hwc",
        "tests/frame_and_touch.cpp", display / "vinefb_reader.cpp", display / "pixel_convert.cpp",
        wayland / "vinefb_sink.cpp", wayland / "input_lines.cpp", "-o", binary,
    ], check=True)
    subprocess.run([binary, root / "vinefb"], check=True, timeout=20)
print("Actual pinned software display and input parser passed with synthetic pixels and taps.")

with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    stage(source, root)
    if "--fixture-copy" in sys.argv:
        build_receiver(root)  # Restricted runners can compile but cannot bind sockets.
        build_policy(root)
        build_zygote(root)
    else:
        check_messages(root)
    engine = root / "tawcroot"
    flags = ["cc", "-std=gnu11", "-D_GNU_SOURCE", "-O2", "-Wall", "-Wextra", "-Werror",
             "-I", engine / "include"]
    for unit in ("origin_trace", "syscalls_fd", "syscalls_fs", "rescue", "loader_exec", "binder", "filter"):
        subprocess.run(flags + ["-ffreestanding", "-fno-strict-aliasing", "-Wframe-larger-than=1024",
                                "-c", engine / f"src/{unit}.c", "-o", root / f"{unit}.o"], check=True)
    binary = root / "check-fd"
    subprocess.run(flags + ["tests/binder_descriptor.c", "-ldl", "-o", binary], check=True)
    subprocess.run([binary], check=True, timeout=10)
    smoke_graphics(root)
    smoke_art_plugin(root)
    smoke_platform_jni(root, "check-vivo-runtime", "libvivo_runtime.so", "OD34_VIVO", False)
    smoke_platform_jni(root, "check-media-jni", "libmedia_jni.so", "OD39_MEDIA", True)
    smoke_platform_jni(root, "check-soundpool", "libsoundpool.so", "OD40_SOUNDPOOL", True)
    smoke_platform_jni(root, "check-audioeffect-jni", "libaudioeffect_jni.so", "OD40_EFFECT", True)
    smoke_platform_jni(root, "check-rtp-jni", "librtp_jni.so", "OD40_RTP", True)
    subprocess.run(flags + ["tests/guest_fd.c", engine / "src/strings.c", engine / "src/dirent_filter.c",
                            "-o", binary], check=True)
    subprocess.run([binary, root], check=True, timeout=20)
    trace = root / "trace"
    trace.mkdir()
    copy = "-DORIGIN_FIXTURE_COPY" if "--fixture-copy" in sys.argv else engine / "src/usercopy.c"
    subprocess.run(flags + ["tests/trace_fd.c", engine / "src/origin_trace.c", engine / "src/strings.c",
                            engine / "src/filter_build.c", copy, "-o", binary], check=True)
    subprocess.run([binary, trace], check=True, timeout=20)

    if "--fixture-copy" not in sys.argv and platform.machine() == "x86_64":
        # Repeat the loader, dependency and file steps using native Linux
        # binaries. Never run firmware, Android code or a cross-architecture VM.
        makefile = engine / "Makefile"
        marker = "$(SRC_T)/src/binder.c"
        makefile.write_text(makefile.read_text().replace(
            marker, "$(SRC_T)/src/origin_trace.c " + marker, 1))
        subprocess.run(["make", "-s", "-C", engine, "-j2", "tawcroot"], check=True, timeout=180)
        loader = root / "build/tawcroot-host/tawcroot"
        fs = root / "rootless/rootfs"
        for folder in ["system/bin", "system/lib64", "lib64", "apex/sample/bin", "apex/sample/lib64"]:
            (fs / folder).mkdir(parents=True, exist_ok=True)
        (fs.parent / "tawcroot").mkdir()
        binary = Path("/usr/bin/sha256sum")
        shutil.copyfile(binary, fs / "system/bin/sha256sum")
        interpreter = Path("/lib64/ld-linux-x86-64.so.2")
        for dest in ("lib64", "apex/sample/bin"):
            shutil.copyfile(interpreter, fs / dest / interpreter.name)
        for line in subprocess.check_output(["ldd", binary], text=True).splitlines():
            cols = line.split()
            if len(cols) >= 3 and cols[1] == "=>" and cols[2].startswith("/"):
                dst = "apex/sample/lib64" if cols[0] == "libc.so.6" else "system/lib64"
                shutil.copyfile(cols[2], fs / dst / Path(cols[0]).name)
        data = bytes(range(256)) * 2137
        sample = "/apex/sample/lib64/sample.dat"
        (fs / sample[1:]).write_bytes(data)
        for entry in fs.rglob("*"):
            if entry.is_file():
                entry.chmod(0o400)

        def guest(*args):
            return subprocess.check_output(
                [loader, "-r", fs, "--host-user", "--", *args], cwd=fs, timeout=20, text=True,
                env={"PATH": "/system/bin", "LD_LIBRARY_PATH": "/apex/sample/lib64:/system/lib64"})

        ld = "/apex/sample/bin/" + interpreter.name
        assert "--list" in guest(ld, "--help")
        assert "/apex/sample/lib64/libc.so.6" in guest(ld, "--list", "/system/bin/sha256sum")
        assert guest("/system/bin/sha256sum", sample).split() == [hashlib.sha256(data).hexdigest(), sample]
        print("Linux x86_64 tawcroot loader, dependency and private file hash trial passed.")
        # Check the service-only config bind with the same native loader. The
        # real linker configuration is generated on-device, never executed here.
        manager = fs / "manager-linkerconfig"
        regular = fs / "linkerconfig"
        for folder, text in ((regular, "ordinary"), (manager, "bootstrap")):
            folder.mkdir()
            (folder / "ld.config.txt").write_text(text)
        path = "/linkerconfig/ld.config.txt"
        normal = guest("/system/bin/sha256sum", path)
        override = subprocess.check_output(
            [loader, "-r", fs, "--host-user", "-b", str(manager) + ":/linkerconfig:ro",
             "--", "/system/bin/sha256sum", path], cwd=fs, timeout=10, text=True,
            env={"LD_LIBRARY_PATH": "/apex/sample/lib64:/system/lib64"})
        assert normal.split() == [hashlib.sha256(b"ordinary").hexdigest(), path]
        assert override.split() == [hashlib.sha256(b"bootstrap").hexdigest(), path]
        assert normal == guest("/system/bin/sha256sum", path)
        print("Service-only config bind passed. Other processes retain the original config.")
        config = fs / "framework-linkerconfig"
        config.mkdir()
        cmdline = config / "cmdline"
        value = b"/system/bin/app_process64\0"
        cmdline.write_bytes(value)
        cmdline.chmod(0o400)
        (fs / "proc/self").mkdir(parents=True, exist_ok=True)
        output = subprocess.check_output(
            [loader, "-r", fs, "--host-user", "-b", str(config) + ":/linkerconfig:ro",
             "-b", str(cmdline) + ":/proc/self/cmdline:ro", "--", "/system/bin/sha256sum", "/proc/self/cmdline"],
            cwd=fs, timeout=10, text=True, env={"LD_LIBRARY_PATH": "/apex/sample/lib64:/system/lib64"})
        assert output.split() == [hashlib.sha256(value).hexdigest(), "/proc/self/cmdline"]
        assert not (fs / "proc/self/cmdline").exists()
        print("Single-file guest cmdline bind exposes only the fixed argv[0].")
        smoke_binder(engine, loader, fs)
        smoke_registry(loader, fs)
        smoke_zygote(loader, fs)
