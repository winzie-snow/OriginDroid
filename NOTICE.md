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
crash reporting. The 0.3 build applies the 2026-12-29 OriginDroid file
descriptor compatibility patch to temporary copies of tawcroot's
syscalls_fd.c and syscalls_fs.c. The archive includes the original sources,
patch, additional header and build script. No guest images are supplied. Waydroid and LineageOS images
carry their own licenses. The app uses AndroidX and Jetpack Compose (Apache-2.0).

Corresponding sources and build instructions
- https://github.com/winzie-snow/OriginDroid/tree/feat/native-runtime
- https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c
