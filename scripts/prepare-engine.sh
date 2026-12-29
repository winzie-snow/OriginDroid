#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/.."
pin=99f64b19a62500f03ee3b82175fe06ebcf54299c
dest=third_party/wayondroid
if [[ ! -e "$dest" ]]; then
  git init -q "$dest"
  git -C "$dest" fetch --depth=1 https://github.com/yoro1836/wayondroid.git "$pin"
  git -C "$dest" checkout -q --detach FETCH_HEAD
fi
test "$(git -C "$dest" rev-parse HEAD)" = "$pin"
git -C "$dest" diff --exit-code HEAD
cmp LICENSE "$dest/LICENSE"
cmp notices/TAWC-MIT.txt "$dest/tawcroot/LICENSE.MIT"
echo "Verified Wayondroid $pin"

# Only the read-only inspector uses the Zstandard decoder.
zpin=f8745da6ff1ad1e7bab384bd1f9d742439278e99
zdir=third_party/zstd
if [[ ! -e "$zdir" ]]; then
  git init -q "$zdir"
  git -C "$zdir" fetch --depth=1 https://github.com/meta/zstd.git "$zpin"
  git -C "$zdir" checkout -q --detach FETCH_HEAD
fi
test "$(git -C "$zdir" rev-parse HEAD)" = "$zpin"
git -C "$zdir" diff --exit-code HEAD
cmp notices/ZSTD-BSD.txt "$zdir/LICENSE"
echo "Verified Zstandard $zpin"
