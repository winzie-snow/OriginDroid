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
