"""Stage the pinned tawcroot on a temporary copy and build two ARM64 helpers."""
# SPDX-License-Identifier: GPL-3.0-only
import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SOURCES = {
    "syscalls_fd.c": "72c8121d6d7f33aeacef5d6e1ef8fe7344c719d30c17784a0d6ba8c846130c52",
    "syscalls_fs.c": "3aac6fe37ea4f67a08736817ddab09221f4a5fa8ea1369661057a8f8da1023e9",
}


def stage(source: Path, dest: Path):
    for subdir in ("scripts/lib", "tawcroot"):
        shutil.copytree(source / subdir, dest / subdir)
    (dest / "deps").mkdir()
    shutil.copyfile(source / "deps/deps.list", dest / "deps/deps.list")
    for name, expected in SOURCES.items():
        if hashlib.sha256((dest / "tawcroot/src" / name).read_bytes()).hexdigest() != expected:
            raise ValueError(f"Review the fd patch before changing the pinned {name}")
    shutil.copyfile(ROOT / "app/src/main/cpp/origin_fd.h", dest / "tawcroot/include/origin_fd.h")
    with (ROOT / "scripts/guest-fd.patch").open("rb") as patch:
        subprocess.run(["patch", "-p1", "--batch", "--fuzz=0"], cwd=dest, stdin=patch, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="origindroid-tools-") as tmp:
        root = Path(tmp)
        stage(args.source, root)
        subprocess.run(["bash", "tawcroot/build.sh", "--abi=aarch64"], cwd=root, check=True)
        args.destination.mkdir(parents=True, exist_ok=True)
        for name in ("libtawcroot.so", "libbinderd.so"):
            shutil.copy2(root / "app/src/main/jniLibs/arm64-v8a" / name, args.destination / name)


if __name__ == "__main__":
    main()
