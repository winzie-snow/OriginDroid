# OriginDroid

OriginDroid is distributed under GNU GPL version 3. See LICENSE.

This application builds selected native components from yoro1836/Wayondroid
at 99f64b19a62500f03ee3b82175fe06ebcf54299c, licensed under GNU GPL version 3.
Wayondroid credits TAWC by Sophie Winter. The original MIT notice is reproduced
in TAWC-MIT.txt. Copyright in upstream work remains with the respective authors.
Included upstream source files retain their original notices. The matching
source archive includes the upstream README, credits and licensing information.

OriginDroid's integration dated 2026-12-29 adds its own ARM64 host, native
process driver, guest display binding, container import, input handling and
crash reporting. The 0.5 build applies OriginDroid's 2026-12-29 descriptor
compatibility, tracing marker and diagnostic changes to temporary copies of tawcroot's
build.sh, syscalls_fd.c, syscalls_fs.c, loader_exec.c, rescue.c, filter.c
and binder.c. The archive includes original sources, the patch, additional
C source, headers and build script. No guest images are supplied. Waydroid and LineageOS images
carry their own licenses. The app uses AndroidX and Jetpack Compose (Apache-2.0).

Corresponding sources and build instructions
- https://github.com/winzie-snow/OriginDroid/tree/feat/native-runtime
- https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c

The OTA reader uses the Zstandard 1.5.7 decoder under its BSD license.
Copyright (c) Meta Platforms, Inc. and affiliates. All rights reserved.
The complete notice is in ZSTD-BSD.txt. The matching source archive includes
the decoder sources at https://github.com/meta/zstd/tree/f8745da6ff1ad1e7bab384bd1f9d742439278e99.
