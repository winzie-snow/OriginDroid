#!/usr/bin/env python3
"""Prepare one no-ramdisk Android 13 ARM64 guest locally, using only Python 3.10+."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import sys
import tempfile
import urllib.request
import zipfile

# Public Waydroid OTA metadata at 822ad6d4603a66c9a009e41918ebfda9e6912a86.
# Each 'id' is the SHA-256 of the corresponding download, not the uncompressed image.
PACKAGES = {
    "system.img": (
        "https://sourceforge.net/projects/waydroid/files/images/system/lineage/waydroid_arm64_only/lineage-20.0-20260927-VANILLA-waydroid_arm64_only-system.zip/download",
        733009660,
        "a7806741ea8ca5be917d0c66b031d97a60abb7a95031ca5b35c40620b6273ccd",
    ),
    "vendor.img": (
        "https://sourceforge.net/projects/waydroid/files/images/vendor/waydroid_arm64_only/lineage-20.0-20261022-MAINLINE-waydroid_arm64_only-vendor.zip/download",
        77356908,
        "b634f6376cd20accfa835a78381e16f076057f8ca9a538a17282f25af04b44cc",
    ),
}
OUTPUT = "Waydroid-13-arm64-only.vrom"
CHUNK = 1024 * 1024


def copy_and_hash(source, destination, expected):
    """Read bounded chunks. The destination may be None for verification."""
    digest = hashlib.sha256()
    total = 0
    while block := source.read(CHUNK):
        total += len(block)
        if total > expected:
            raise ValueError("More bytes than expected")
        digest.update(block)
        if destination is not None:
            destination.write(block)
    if total != expected:
        raise ValueError(f"Expected {expected} bytes, received {total}")
    return digest.hexdigest()


def get_package(folder, package, offline):
    url, size, checksum = package
    filename = url.split("/")[-2]
    path = folder / filename
    if path.exists():
        print(f"Checking {filename}", flush=True)
        with path.open("rb") as src:
            if copy_and_hash(src, None, size) != checksum:
                raise ValueError(f"SHA-256 mismatch in {path}. Move that file aside and download again.")
    else:
        if offline:
            raise FileNotFoundError(f"Missing {path}")
        print(f"Downloading {filename} ({size / 1e6:.1f} MB)", flush=True)
        try:
            with tempfile.TemporaryDirectory(dir=folder) as tmp:
                partial = Path(tmp) / "part"
                request = urllib.request.Request(url, headers={"User-Agent": "OriginDroid-Image-Prep/1.0"})
                with urllib.request.urlopen(request, timeout=90) as src, partial.open("wb") as dst:
                    if not src.geturl().startswith("https://"):
                        raise ValueError("Expected an HTTPS download")
                    if copy_and_hash(src, dst, size) != checksum:
                        raise ValueError("Download did not match the Waydroid SHA-256")
                partial.rename(path)
        except (OSError, ValueError) as exc:
            raise ValueError(f"{exc}. Use a browser to download {url} as {path}, then rerun.") from exc
    return path


def pack(paths, output):
    if output.exists():
        raise FileExistsError(f"{output} already exists. Move it aside before running again.")
    hashes = {}
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        partial = Path(tmp) / "guest.vrom"
        with zipfile.ZipFile(partial, "x", compression=zipfile.ZIP_STORED, allowZip64=True) as dest:
            for image in ("system.img", "vendor.img"):
                with zipfile.ZipFile(paths[image]) as archive:
                    entries = [e for e in archive.infolist() if e.filename == image]
                    if len(entries) != 1 or any(e.filename.endswith("ramdisk.img") for e in archive.infolist()):
                        raise ValueError(f"Expected exactly one top-level {image} and no ramdisk")
                    info = entries[0]
                    if info.file_size < 1082 or info.file_size > 8 * 1024**3:
                        raise ValueError(f"Unexpected size for {image}")
                    if shutil.disk_usage(output.parent).free < info.file_size + 1024**2:
                        raise OSError(f"Insufficient storage to add {image}")
                    print(f"Packing {image} ({info.file_size / 1e6:.1f} MB)", flush=True)
                    with archive.open(info) as src:
                        if src.read(1082)[1080:] != b"\x53\xef":
                            raise ValueError(f"{image} lacks the expected raw ext filesystem signature")
                    with archive.open(info) as src, dest.open(image, "w", force_zip64=True) as dst:
                        hashes[image] = copy_and_hash(src, dst, info.file_size)
            # Put the manifest after the streams. Upstream locates it by name using ZipFile.
            manifest = {
                "kind": "waydroid",
                "displayName": "Waydroid 13 ARM64 Vanilla",
                "androidVersion": "13",
                "apiLevel": 33,
                "supportedAbis": ["arm64-v8a"],
                "has32BitSupport": False,
                "sha256": hashes,
            }
            dest.writestr("manifest.json", json.dumps(manifest, indent=2))
        with zipfile.ZipFile(partial) as final:
            if sorted(final.namelist()) != ["manifest.json", "system.img", "vendor.img"]:
                raise ValueError("Unexpected package layout")
            if json.loads(final.read("manifest.json")) != manifest:
                raise ValueError("Manifest check failed")
        partial.rename(output)
    return hashes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dir", type=Path, default=Path.cwd(), help="Local ZIP cache and output folder")
    parser.add_argument("--offline", action="store_true", help="Use only the two ZIPs already in the folder")
    args = parser.parse_args()
    args.dir.mkdir(parents=True, exist_ok=True)
    output = args.dir / OUTPUT
    if output.exists():
        parser.error(f"{output} exists. It has not been changed.")
    paths = {}
    for image, package in PACKAGES.items():
        paths[image] = get_package(args.dir, package, args.offline)
        print(f"{image} ZIP SHA-256 verified")
    for image, digest in pack(paths, output).items():
        print(f"{image} SHA-256 {digest}")
    print(f"Import in Wayondroid: {output} ({output.stat().st_size} bytes)")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, zipfile.BadZipFile, EOFError) as error:
        sys.exit(f"Could not prepare the guest: {error}")
