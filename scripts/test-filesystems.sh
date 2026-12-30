#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Only generated dummy data. Do not import any files from a phone.
set -euo pipefail
dir="${1:?provide an empty temporary directory}"
src="$dir/tree"
mkdir -p "$src/system/"{apex/com.android.runtime,framework,etc/init/hw,priv-app/ExampleSystemUI,bin}
ln -s /system/bin/init "$src/init"
touch "$src/system/framework/services.jar" "$src/system/priv-app/ExampleSystemUI/ExampleSystemUI.apk"
touch "$src/system/etc/init/hw/init.zygote64.rc" "$src/system/apex/com.android.art.capex"
printf 'ro.build.version.sdk=35\nignored.private.key=PRIVATE_FIXTURE\n' > "$src/system/build.prop"
# Exercise multi-block directory traversal and a compressed regular inode.
for n in {1..320}; do touch "$src/system/framework/generated-$n.jar"; done
dd if=/dev/zero of="$src/system/apex/fixture.apex" bs=4096 count=20 status=none
mkfs.erofs -zlz4 "$dir/system.erofs" "$src"
mke2fs -q -t ext4 -b 4096 -d "$src" -F "$dir/system.ext4" 8192
