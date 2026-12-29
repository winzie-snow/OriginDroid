#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Ship corresponding source next to each debug APK, including upstream notices.
set -euo pipefail
cd "$(dirname "$0")/.."
root="$PWD"
engine=third_party/wayondroid
scratch="$(mktemp -d)"
trap 'rm -rf -- "$scratch"' EXIT
src="$scratch/OriginDroid"
mkdir -p "$src/$engine"
git archive HEAD | tar -x -C "$src"
# Select tracked sources and build inputs only. Do not copy generated products,
# downloaded guest data, developer configuration or the CI signing key.
git -C "$engine" archive HEAD -- LICENSE README.md app/src/main/cpp rom/hwc \
  tawcroot scripts/lib deps/deps.list | tar -x -C "$src/$engine"
{
  echo "OriginDroid $(git rev-parse HEAD)"
  echo "Zstandard $(git -C third_party/zstd rev-parse HEAD)"
  echo "Wayondroid $(git -C "$engine" rev-parse HEAD)"
} > "$src/REVISIONS.txt"
mkdir -p "$src/third_party/zstd"
git -C third_party/zstd archive HEAD -- LICENSE COPYING lib/common lib/decompress lib/zstd.h \
    lib/zstd_errors.h lib/zdict.h | tar -x -C "$src/third_party/zstd"
cmp "$src/notices/ZSTD-BSD.txt" "$src/third_party/zstd/LICENSE"
cmp "$src/LICENSE" "$src/$engine/LICENSE"
cmp "$src/notices/TAWC-MIT.txt" "$src/$engine/tawcroot/LICENSE.MIT"
cd "$scratch"
python3 - <<'PY'
from pathlib import Path
for path in Path("OriginDroid").rglob("*"):
    if path.is_symlink():
        assert path.resolve().is_relative_to(Path("OriginDroid").resolve()), path
    if not path.is_file():
        continue
    assert path.suffix.lower() not in {
        ".apk", ".img", ".vrom", ".zip", ".jks", ".p12", ".key",
        ".keystore", ".pk8", ".pem", ".so", ".o", ".a"
    }, path
    if path.stat().st_size < 100000:
        assert b"-----BEGIN " + b"PRIVATE KEY-----" not in path.read_bytes(), path
PY
zip -qry OriginDroid-source.zip OriginDroid
mv OriginDroid-source.zip "$root/OriginDroid-source.zip"
cat "$src/REVISIONS.txt"
