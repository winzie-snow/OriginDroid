"""Exercise upstream software frames and input on a Linux host. No Android guest runs."""
from pathlib import Path
import subprocess
import sys
import tempfile
from native_tools import stage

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
    engine = root / "tawcroot"
    flags = ["cc", "-std=gnu11", "-D_GNU_SOURCE", "-O2", "-Wall", "-Wextra", "-Werror",
             "-I", engine / "include"]
    for unit in ("origin_trace", "syscalls_fd", "syscalls_fs", "rescue", "loader_exec", "binder", "filter"):
        subprocess.run(flags + ["-ffreestanding", "-fno-strict-aliasing", "-Wframe-larger-than=1024",
                                "-c", engine / f"src/{unit}.c", "-o", root / f"{unit}.o"], check=True)
    binary = root / "check-fd"
    subprocess.run(flags + ["tests/guest_fd.c", engine / "src/strings.c", engine / "src/dirent_filter.c",
                            "-o", binary], check=True)
    subprocess.run([binary, root], check=True, timeout=20)
    trace = root / "trace"
    trace.mkdir()
    copy = "-DORIGIN_FIXTURE_COPY" if "--fixture-copy" in sys.argv else engine / "src/usercopy.c"
    subprocess.run(flags + ["tests/trace_fd.c", engine / "src/origin_trace.c", engine / "src/strings.c",
                            engine / "src/filter_build.c", copy, "-o", binary], check=True)
    subprocess.run([binary, trace], check=True, timeout=20)
