#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# D8 builds a single, independent DEX. No OTA, phone or emulator is used.
set -euo pipefail
sdk="${1:?Android SDK required}"
dest="${2:?asset directory required}"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
tools="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)"
mkdir -p "$tmp/out" "$dest"
javac --release 8 -d "$tmp" guest-probe/OriginProbe.java guest-probe/OriginFramework.java
# Exercise the computation on the build JDK only. Android identity is checked on the phone.
result="$(java -cp "$tmp" OriginProbe 0123456789abcdef0123456789abcdef)"
[[ "$result" == $'OD16_ENTER\nOD16_OK fedcba9876543210fedcba9876543210-c9093395 '* ]]
if java -cp "$tmp" OriginProbe short >/dev/null 2>&1; then exit 1; fi
# Host Java must never pass the native Android framework checks.
if java -cp "$tmp" OriginFramework 0123456789abcdef0123456789abcdef >"$tmp/host" 2>/dev/null; then exit 1; fi
[[ "$(cat "$tmp/host")" == "OD24_ENTER" ]]
# The class only uses Java 8 core APIs supported by the guest. D8 can
# translate it directly, before Gradle resolves the app's Android platform.
"$tools/d8" --release --min-api 31 --no-desugaring \
    --output "$tmp/out" "$tmp/OriginProbe.class" "$tmp/OriginFramework.class"
cp "$tmp/out/classes.dex" "$dest/origin-probe.dex"
echo "Verified host Java challenge and built the standalone guest DEX"
# Debug-only guest PIE. Link to the guest's Bionic at execution time.
cc="${3:?NDK required}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android31-clang"
"$cc" -std=gnu11 -O2 -Wall -Wextra -Werror -fPIE -pie -Wl,-z,max-page-size=16384 \
    guest-probe/binder_probe.c -ldl -o "$dest/origin-binder"
"$cc" -std=gnu11 -O2 -Wall -Wextra -Werror -fPIE -pie -Wl,-z,max-page-size=16384 \
    guest-probe/zygote_probe.c -o "$dest/origin-zygote"
