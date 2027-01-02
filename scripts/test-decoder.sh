#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/.."
java_home="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
z=third_party/zstd/lib
mkdir -p "$1"
cc -std=gnu11 -shared -fPIC -O2 -DZSTD_DISABLE_ASM=1 -DZSTD_LEGACY_SUPPORT=0 \
    -I"$java_home/include" -I"$java_home/include/linux" -I"$z" \
    app/src/main/cpp/ota_zstd.c "$z"/common/*.c "$z"/decompress/*.c -o "$1/libota_zstd.so"

ero=third_party/erofs
lz4=third_party/lz4/lib
cc -std=gnu11 -shared -fPIC -O2 -ffunction-sections -fdata-sections -fvisibility=hidden \
    -DNDEBUG -D_GNU_SOURCE -DHAVE_CONFIG_H -DZSTD_DISABLE_ASM=1 -DZSTD_LEGACY_SUPPORT=0 \
    -I"$java_home/include" -I"$java_home/include/linux" -Iapp/src/main/cpp/erofs \
    -I"$ero/include" -I"$lz4" -I"$z" app/src/main/cpp/erofs/reader.c \
    "$ero"/lib/{data,namei,zmap,decompress}.c "$lz4/lz4.c" "$z"/common/*.c "$z"/decompress/*.c \
    -Wl,--gc-sections,-z,defs -lz -o "$1/liborigin_erofs.so"
