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
    subprocess.run(flags + ["-ffreestanding", "-fsyntax-only", engine / "src/syscalls_fd.c",
                            engine / "src/syscalls_fs.c"], check=True)
    binary = root / "check-fd"
    subprocess.run(flags + ["tests/guest_fd.c", engine / "src/strings.c", engine / "src/dirent_filter.c",
                            "-o", binary], check=True)
    subprocess.run([binary, root], check=True, timeout=20)
