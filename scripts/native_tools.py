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
    "src/proc_shadow.c": "b3fd99bf22c6aba7e7b0e5eb18f0ccfcbf6d8a6780240e70de0da108e0cb9049",
    "src/main.c": "da6e0dde32c91432db8580b4f3d399179926a16b7440e7b0b5f05014443f7af4",
    "build.sh": "0bacb623330c26aad9f73cefe5eb2777709220a07fd27b5c3e2c97cc4e061caa",
    "src/binder.c": "dd022b3a357a88bb862a135e7fe915d2b0c002d47a58827830cd63c9b86e0079",
    "src/filter.c": "1fe56519dfd2fcb2445dc6cc0a0544897e4d13270387564167153ce4d7f93b7b",
    "src/loader_exec.c": "301c2e811185e7b2d4c267b569e2e069a56a2f59ae98529e98e01d82946a17ef",
    "src/rescue.c": "b05ea78297d6f710ae3bb9129a196344d50f9b6011cd96321b049790c79ef47d",
    "src/syscalls_fd.c": "72c8121d6d7f33aeacef5d6e1ef8fe7344c719d30c17784a0d6ba8c846130c52",
    "src/syscalls_fs.c": "3aac6fe37ea4f67a08736817ddab09221f4a5fa8ea1369661057a8f8da1023e9",
}


def stage(source: Path, dest: Path):
    for subdir in ("scripts/lib", "tawcroot"):
        shutil.copytree(source / subdir, dest / subdir)
    (dest / "deps").mkdir()
    shutil.copyfile(source / "deps/deps.list", dest / "deps/deps.list")
    for name, expected in SOURCES.items():
        if hashlib.sha256((dest / "tawcroot" / name).read_bytes()).hexdigest() != expected:
            raise ValueError(f"Review the fd patch before changing the pinned {name}")
    for name in ("origin_fd.h", "origin_registry.h", "origin_trace.h", "origin_trace.c"):
        folder = "include" if name.endswith(".h") else "src"
        shutil.copyfile(ROOT / "app/src/main/cpp" / name, dest / "tawcroot" / folder / name)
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
