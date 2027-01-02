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

# Package independent filesystems as minimal APEX-shaped test archives.
# The generated header bytes are data for the inspector, never executable.
export FIX_DIR="$dir"
mkdir -p "$dir/runtime/"{bin,lib64/bionic} "$dir/art/"{lib64,bin,javalib} \
    "$dir/stats/"{lib64,bin} "$dir/adbd/"{lib64,bin} \
    "$dir/modules/system/"{apex,bin,lib64,etc/init/hw} "$dir/modules/etc/vintf"
python3 - <<'PY'
import os,random,shutil,struct,zipfile
from pathlib import Path
base=Path(os.environ["FIX_DIR"])
header = b'\x7fELF\x02\x01\x01' + bytes(9) + b'\x03\0\xb7\0' + bytes(44)
for path in ["runtime/bin/linker64", "runtime/lib64/bionic/libc.so", "runtime/lib64/bionic/libdl.so",
             "runtime/lib64/bionic/libm.so", "art/lib64/libart.so", "art/bin/dex2oat64", "art/bin/artd",
             "modules/system/bin/app_process64", "modules/system/bin/init", "modules/system/bin/servicemanager",
             "modules/system/bin/surfaceflinger"]:
    (base/path).write_bytes(header + (path.encode() + b'\0'*46)*2200)
# Program headers and a dynamic table containing a transitive dependency.
# There are no machine instructions in these generated ELF test records.
def record(path, deps=(), interp=b""):
    buf=bytearray(4096)
    buf[:len(header)]=header
    struct.pack_into("<IQQ",buf,20,1,0x2400,64)
    struct.pack_into("<HHH",buf,52,64,56,3 if interp else 2)
    def ph(i,t,flags,off,size):
        struct.pack_into("<II6Q",buf,64+56*i,t,flags,off,0x2000+off,0,size,size,8)
    ph(0,1,5,0,len(buf))
    ph(1,2,4,256,16*(len(deps)+3))
    if interp:
        ph(2,3,4,768,len(interp)+1)
        buf[768:768+len(interp)]=interp
    strings=b"\0"
    for i,name in enumerate(deps):
        struct.pack_into("<QQ",buf,256+16*i,1,len(strings))
        strings+=name.encode()+b"\0"
    # Large dependency lists can extend beyond the usual string table at 512.
    dynamic_end=256+16*(len(deps)+3)
    start=512 if dynamic_end<=512 and len(strings)<=256 else 1024
    assert dynamic_end <= (768 if interp else start) and start+len(strings)<=len(buf)
    struct.pack_into("<4Q",buf,256+16*len(deps),5,0x2000+start,10,len(strings))
    buf[start:start+len(strings)]=strings
    (base/path).write_bytes(buf + (path.encode()+bytes(32))*2400)
record("modules/system/bin/toybox",["libc.so","libone.so"],b"/system/bin/linker64")
record("modules/system/lib64/libone.so",["libtwo.so"])
record("modules/system/lib64/libtwo.so",["libone.so","libm.so"])
record("runtime/bin/linker64")
for name in ("libc","libdl","libm"):
    record("runtime/lib64/bionic/"+name+".so")
record("art/lib64/libart.so",["libc.so","libnativeloader.so","libstatspull.so"])
# This root is dlopened only during the Zygote trial. No executable guest code.
record("art/lib64/libadbconnection.so",["libart.so","libadbconnection_client.so"])
record("adbd/lib64/libadbconnection_client.so",["libclient_fixture.so","libc.so"])
record("adbd/lib64/libunrelated.so")
record("adbd/bin/adbd")
record("libclient_fixture.so",["libadbconnection_client.so","libm.so"])
# An OEM Zygote root outside the normal app_process64 graph. The second
# object closes a cycle and also reuses a framework dependency.
record("vivo-runtime.elf",["libandroid_runtime.so","libvivo_fixture.so","libc.so"])
record("vivo-dep.elf",["libvivo_runtime.so","libfixture_ext.so","libm.so"])
record("vivo-linked.elf",["libandroid_runtime.so","libbinder.so","libc.so","libvivo_runtime.so"],b"/system/bin/linker64")
record("javacrypto.elf",["libnativehelper.so","libpreload_fixture.so","libc.so"])
record("jnigraphics.elf",["libandroid.so","libpreload_fixture.so"])
record("preload-edge.elf",["libjnigraphics.so","libm.so"])
record("media-jni.elf",["libandroid_runtime.so","libmedia_fixture.so","libc.so"])
record("media-edge.elf",["libmedia_jni.so","libpreload_fixture.so"])
# These dynamically loaded libraries share a dependency that leads back to SoundPool.
record("soundpool.elf",["libaudio_fixture.so","libmedia_fixture.so"])
record("effect.elf",["libaudio_fixture.so","libm.so"])
record("rtp.elf",["libaudio_fixture.so","libc.so"])
record("audio-edge.elf",["libsoundpool.so","libm.so"])
# The stats dependency is deliberately absent from system/lib64. The
# generated library reaches a second module file and then a system file.
record("stats/lib64/libstatspull.so",["libstatssocket.so","libc.so"])
record("stats/lib64/libstatssocket.so",["libstats_testdep.so","libstatspull.so"])
record("stats/lib64/libunrelated.so")
record("stats/bin/statsd")
record("modules/system/lib64/libstats_testdep.so",["libc.so"])
record("art/bin/dalvikvm64",["libnativehelper.so","libc.so"],b"/system/bin/linker64")
record("modules/system/bin/servicemanager",["libbinder.so","libc.so"],b"/system/bin/linker64")
record("modules/system/bin/service",["libbinder.so","libc.so"],b"/system/bin/linker64")
record("modules/system/bin/app_process64",["libandroid_runtime.so","libbinder.so","libc.so"],b"/system/bin/linker64")
# The usual graph has no edge to libandroid.so. Its own private dependency
# leads back to the same library. Also exercise an explicitly linked variant.
record("modules/system/lib64/libandroid.so",["libandroid_runtime.so","libgraphics_fixture.so"])
record("modules/system/lib64/libgraphics_fixture.so",["libandroid.so","libc.so"])
record("app-linked.elf",["libandroid_runtime.so","libbinder.so","libc.so","libandroid.so"],b"/system/bin/linker64")
record("modules/system/lib64/libandroid_runtime.so",["libart.so","libfixture_ext.so","libgui.so","libcodec2_vndk.so",
       "android.hardware.camera.device@3.2.so"])
record("modules/system/lib64/android.hardware.camera.device@3.2.so",["android.hardware.camera.common@1.0.so"])
record("modules/system/lib64/android.hardware.camera.common@1.0.so",["libc.so"])
# Reproduce the reported entry number and length with an AOSP helper name.
# Repeat libc so deduplicating the work queue must not change the ordinal.
record("modules/system/lib64/libgui.so",["libc.so","libm.so","libdl.so","libbinder.so",
       "libart.so","libc.so","android.hidl.token@1.0-utils.so"])
record("modules/system/lib64/android.hidl.token@1.0-utils.so",["android.hidl.token@1.0.so"])
record("modules/system/lib64/android.hidl.token@1.0.so",["libc.so"])
# AOSP's exact buffer pool name, at the ordinal and length from the 0.26 report.
# Deliberately repeat a helper, and include an older, unrequested interface.
record("modules/system/lib64/libcodec2_vndk.so",
       ["libc.so","libm.so","libdl.so","libbinder.so","android.hidl.token@1.0-utils.so"]*4 +
       ["libstagefright_bufferpool@2.0.1.so"])
record("modules/system/lib64/libstagefright_bufferpool@2.0.1.so",["android.hardware.media.bufferpool@2.0.so"])
record("modules/system/lib64/android.hardware.media.bufferpool@2.0.so",["libc.so"])
record("modules/system/lib64/libstagefright_bufferpool@2.0.so",["libc.so"])
(base/"modules/system_ext/lib64").mkdir(parents=True)
record("modules/system_ext/lib64/libfixture_ext.so",["libm.so"])
(base/"modules/system/etc/init/servicemanager.rc").write_text(
    "service servicemanager /system/bin/servicemanager\n    class core\n    user system\n    group system readproc\n")
record("modules/system/lib64/libbinder.so",["libsmdep.so","libc.so"])
record("modules/system/lib64/libsmdep.so",["libm.so"])
(base/"boot-bin").mkdir()
(base/"boot-lib").mkdir()
record("boot-bin/linker64")
record("boot-lib/libc.so",["libdl.so"])
record("boot-lib/libm.so",["libc.so"])
record("boot-lib/libdl.so")
record("manager.elf",["libbinder.so","libc.so"],b"/system/bin/bootstrap/linker64")
record("bad-linker.elf",["libc.so"],b"/system/bin/linker64")
(base/"modules/system/etc/selinux").mkdir()
(base/"modules/system/etc/selinux/plat_service_contexts").write_text(
    "# fixture\nmanager  u:object_r:service_manager_service:s0\n* u:object_r:default_android_service:s0\n")
record("probe.elf",["libc.so","libdl.so"],b"/system/bin/linker64")
record("bad-probe.elf",["libsmdep.so","libc.so"],b"/system/bin/linker64")
for lib in ("libnativehelper","libopenjdk","libjavacore","libnativeloader"):
    record("art/lib64/"+lib+".so",["libc.so"])
record("modules/system/lib64/libartpalette-system.so",["libone.so","libpalette_dep.so"])
record("modules/system/lib64/libpalette_dep.so",["libc.so"])
apex=base/"modules/system/apex"
def jar(parent,name):
    dest=parent/"javalib"
    dest.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(dest/(name+".jar"),"w") as z:
        z.writestr("classes.dex",b"dex\n039\0"+bytes(104))
for name in ("core-oj","core-libart","okhttp","bouncycastle","apache-xml"):
    jar(base/"art",name)
jar(apex/"com.android.i18n","core-icu4j")
jar(apex/"com.android.conscrypt","conscrypt")
def fragment(parent,paths):
    dest=parent/"etc/classpaths"
    dest.mkdir(parents=True,exist_ok=True)
    data=bytearray()
    for path in paths:
        msg=bytes([10,len(path)])+path.encode()+bytes([16,1])
        data+=bytes([10,len(msg)])+msg
    (dest/"bootclasspath.pb").write_bytes(data)
fragment(base/"art",["/apex/com.android.art/javalib/"+j+".jar"
                     for j in ("core-oj","core-libart","okhttp","bouncycastle","apache-xml")])
fragment(apex/"com.android.i18n",["/apex/com.android.i18n/javalib/core-icu4j.jar"])
fragment(apex/"com.android.conscrypt",["/apex/com.android.conscrypt/javalib/conscrypt.jar"])
fragment(base/"modules/system",["/system/framework/framework.jar","/system_ext/framework/fixture.jar"])
fragment(base/"adbd",["/apex/com.android.adbd/javalib/never.jar"])
# The boot JNI root shares libstatssocket with ART and needs a new platform
# dependency. Leave the original standalone ART fixtures untouched.
stats=base/"stats-jni"
shutil.copytree(base/"stats",stats)
statsjar="/apex/com.android.os.statsd/javalib/framework-statsd.jar"
jar(stats,"framework-statsd")
fragment(stats,[statsjar])
fragment(base/"stats-system-fragment",["/system/framework/framework.jar","/system_ext/framework/fixture.jar",statsjar])
record("stats-jni/lib64/libstats_jni.so",["libstatssocket.so","libstats_fixture.so","libc.so"])
record("stats-jni/lib64/libc.so",["libmust_not_load.so"])
record("libstats_fixture.so",["libstats_jni.so","libm.so"])
# Only the selected boot JARs should bring in JNI. Include a cycle, an
# unused service, a Bionic decoy and a previously unseen guest dependency.
connect=base/"tethering"
(connect/"lib64").mkdir(parents=True)
for name in ("framework-connectivity","framework-connectivity-t"):
    jar(connect,name)
jarpath="/apex/com.android.tethering/javalib/"
fragment(connect,[jarpath+"framework-connectivity.jar",jarpath+"framework-connectivity-t.jar"])
fragment(base/"t-system",["/system/framework/framework.jar","/system_ext/framework/fixture.jar",
                          jarpath+"framework-connectivity-t.jar"])
record("tethering/lib64/libframework-connectivity-jni.so",["libandroid.so","libc.so"])
record("tethering/lib64/libframework-connectivity-tiramisu-jni.so",["libprivate_net.so","libnativehelper.so"])
record("tethering/lib64/libprivate_net.so",["libframework-connectivity-tiramisu-jni.so","libplatform_net.so","libc.so"])
record("tethering/lib64/libservice-connectivity.so")
record("tethering/lib64/libc.so",["libmust_not_load.so"])
record("libplatform_net.so",["libm.so"])
for name in ("system/framework/framework.jar","system_ext/framework/fixture.jar"):
    dest=base/"modules"/name
    dest.parent.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(dest,"w") as z: z.writestr("classes.dex",b"dex\n039\0"+bytes(104))
with zipfile.ZipFile(base/"modules/system/framework/framework-res.apk","w") as z:
    z.writestr("resources.arsc",b"fixture")
    z.writestr("AndroidManifest.xml",b"fixture")
(apex/"com.android.i18n/lib64").mkdir()
record("modules/system/apex/com.android.i18n/lib64/libicu_jni.so",["libc.so"])
(apex/"com.android.i18n/lib64/liboutside.so").symlink_to("/outside")
(apex/"com.android.i18n/etc/icu").mkdir(parents=True)
(apex/"com.android.i18n/etc/icu/icudt75l.dat").write_bytes(b"test")
(apex/"com.android.tzdata/etc/tz").mkdir(parents=True)
(apex/"com.android.tzdata/etc/tz/tzdata").write_bytes(b"test")
props = ("ro.zygote=zygote64\nro.build.version.sdk=35\nro.build.version.release=15\n" +
         "ro.build.version.codename=REL\n" + "unknown=PRIVATE_FIXTURE\n"*3300)
(base/"modules/system/build.prop").write_text(props)
(base/"modules/system/etc/init/hw/init.zygote64.rc").write_text(
    "service zygote /system/bin/app_process64 -Xzygote /system/bin --zygote --start-system-server --socket-name=zygote\n"
    "    user root\n    socket zygote stream 660 root system\n    socket usap_pool_primary stream 660 root system\n"
    "    onrestart restart fixture\n" +
    "# example\n"*2000)
(base/"modules/etc/vintf/manifest.xml").write_text("<manifest><hal><name>android.hardware.graphics.composer3</name></hal></manifest>" + " "*32000)
# Retain enough varied data to test both stored and compressed clusters.
rng=random.Random(74)
(base/"runtime/testdata").write_bytes(b"".join(rng.randbytes(8000) + b"test"*5000 for _ in range(40)))
PY
ln -s /system/bin/init "$dir/modules/init"
ln -s /apex/com.android.runtime/bin/linker64 "$dir/modules/system/bin/linker64"
mkfs.erofs -zlz4 "$dir/runtime.img" "$dir/runtime"
mkfs.erofs -zlz4 "$dir/os.statsd.img" "$dir/stats"
mke2fs -q -t ext4 -b 4096 -d "$dir/art" -F "$dir/art.img" 4096
mke2fs -q -t ext4 -b 4096 -d "$dir/adbd" -F "$dir/adbd.img" 4096
mke2fs -q -t ext4 -b 4096 -d "$dir/stats-jni" -F "$dir/stats-jni.img" 2048
python3 - <<'PY'
from pathlib import Path
import os,io,zipfile
base=Path(os.environ["FIX_DIR"])
apex=base/"modules/system/apex"
def package(name,entry,payload,codec=zipfile.ZIP_STORED,version=7):
    with io.BytesIO() as b:
        with zipfile.ZipFile(b,"w") as z:
            z.writestr("apex_manifest.pb",bytes([10,len(name)])+name.encode()+bytes([16,version]))
            z.writestr(entry, payload,compress_type=codec)
        return b.getvalue()
adbd=package("com.android.adbd","apex_payload.img",(base/"adbd.img").read_bytes())
(base/"adbd.apex").write_bytes(adbd)
(base/"adbd.capex").write_bytes(package("com.android.adbd","original_apex",adbd,zipfile.ZIP_DEFLATED))
(base/"stats-jni.apex").write_bytes(package("com.android.os.statsd","apex_payload.img",(base/"stats-jni.img").read_bytes()))
for module in ("art","runtime","os.statsd"):
    name="com.android."+module
    body=(base/(module+".img")).read_bytes()
    data=package(name,"apex_payload.img",body)
    (apex/(name+".apex")).write_bytes(data)
    if module=="os.statsd":
        (base/"stats.capex").write_bytes(package(name,"original_apex",data,zipfile.ZIP_DEFLATED))
    if module=="art":
        for v in (7,8):
            (apex/("compressed%d.capex"%v)).write_bytes(package(name,"original_apex",data,zipfile.ZIP_DEFLATED,v))
    if module=="runtime":
        bad=bytearray(data)
        bad[data.index(body)+1050]^=1
        (apex/"damaged.apex").write_bytes(bad)
PY
mkfs.erofs -zlz4 "$dir/modules.erofs" "$dir/modules"
mkfs.erofs -zlz4hc -C16384 "$dir/large.erofs" "$dir/modules"
mkfs.erofs -Elegacy-compress -zlz4 "$dir/legacy.erofs" "$dir/modules"
mke2fs -q -t ext4 -b 4096 -d "$dir/modules" -F "$dir/modules.ext4" 16384

# Native-only APEX, compressed alias, regular platform fallback and bad providers.
plugin="$dir/plugin"
cp -a "$dir/modules" "$plugin"
apex="$plugin/system/apex/com.android.adbd.apex"
client="$plugin/system/lib64/libadbconnection_client.so"
ln -s /apex/com.android.adbd/lib64/libadbconnection_client.so "$client"
cp "$dir/adbd.apex" "$apex"
mkfs.erofs -zlz4 "$dir/plugin-missing-edge.erofs" "$plugin"
cp "$dir/libclient_fixture.so" "$plugin/system/lib64/"
mkfs.erofs -zlz4 "$dir/plugin.erofs" "$plugin"
cp "$dir/modules/system/apex/com.android.runtime.apex" "$apex"
mkfs.erofs -zlz4 "$dir/plugin-identity.erofs" "$plugin"
rm "$apex"
mkdir -p "$plugin/system_ext/apex"
cp "$dir/adbd.capex" "$plugin/system_ext/apex/com.google.android.adbd.capex"
mke2fs -q -t ext4 -b 4096 -d "$plugin" -F "$dir/plugin.ext4" 16384
rm "$plugin/system_ext/apex/com.google.android.adbd.capex"
cp -a "$dir/adbd" "$plugin/system/apex/com.android.adbd"
private="$plugin/system/apex/com.android.adbd/lib64/libadbconnection_client.so"
printf '\076\000' | dd of="$private" bs=1 seek=18 conv=notrunc status=none
mkfs.erofs -zlz4 "$dir/plugin-wrong-abi.erofs" "$plugin"
unlink "$private"
ln -s libunrelated.so "$private"
mkfs.erofs -zlz4 "$dir/plugin-symlink.erofs" "$plugin"
unlink "$client"
cp "$dir/adbd/lib64/libadbconnection_client.so" "$client"
mkfs.erofs -zlz4 "$dir/plugin-platform.erofs" "$plugin"

# A symlink to the old implementation must never satisfy the exact request.
cp -a "$dir/modules" "$dir/codec"
pool="$dir/codec/system/lib64/libstagefright_bufferpool@2.0.1.so"
mv "$pool" "$dir/pool.elf"
ln -s 'libstagefright_bufferpool@2.0.so' "$pool"
mkfs.erofs -zlz4 "$dir/codec-symlink.erofs" "$dir/codec"

graphics="$dir/graphics"
cp -a "$dir/modules" "$graphics"
cp "$dir/app-linked.elf" "$graphics/system/bin/app_process64"
mkfs.erofs -zlz4 "$dir/graphics-linked.erofs" "$graphics"
cp "$dir/modules/system/bin/app_process64" "$graphics/system/bin/app_process64"
lib="$graphics/system/lib64/libandroid.so"
mv "$lib" "$graphics/system_ext/lib64/libandroid.so"
ln -s ../../system_ext/lib64/libandroid.so "$lib"
mkfs.erofs -zlz4 "$dir/graphics-symlink.erofs" "$graphics"
unlink "$lib"
cp "$graphics/system_ext/lib64/libandroid.so" "$lib"
printf '\076\000' | dd of="$lib" bs=1 seek=18 conv=notrunc status=none
mkfs.erofs -zlz4 "$dir/graphics-wrong-abi.erofs" "$graphics"

network="$dir/network"
cp -a "$dir/modules" "$network"
module="$network/system/apex/com.android.tethering"
cp -a "$dir/tethering" "$module"
cp "$dir/libplatform_net.so" "$network/system/lib64/"
mkfs.erofs -zlz4 "$dir/network.erofs" "$network"
mke2fs -q -t ext4 -b 4096 -d "$network" -F "$dir/network.ext4" 16384

# Exercise StatsD alongside the connectivity and Zygote plugin dependencies.
stats="$dir/stats-framework"
cp -a "$network" "$stats"
stats_module="$stats/system/apex/com.android.os.statsd"
cp "$dir/stats-jni.apex" "$stats_module.apex"
cp "$dir/adbd.apex" "$stats/system/apex/com.android.adbd.apex"
cp "$dir/libclient_fixture.so" "$dir/libstats_fixture.so" "$stats/system/lib64/"
mkfs.erofs -zlz4 "$dir/stats-jni.erofs" "$stats"
mke2fs -q -t ext4 -b 4096 -d "$stats" -F "$dir/stats-jni.ext4" 16384

# Keep the full StatsD, ART plugin and connectivity set in each Vivo fixture.
vivo="$dir/vivo"
cp -a "$stats" "$vivo"
syslib="$vivo/system/lib64/libvivo_runtime.so"
extlib="$vivo/system_ext/lib64/libvivo_runtime.so"
dep="$vivo/system_ext/lib64/libvivo_fixture.so"
cp "$dir/vivo-runtime.elf" "$syslib"
cp "$dir/vivo-dep.elf" "$dep"
cp "$dir/probe.elf" "$extlib"
cp "$dir/probe.elf" "$vivo/system/lib64/libvivo_unused.so"
mkfs.erofs -zlz4 "$dir/vivo.erofs" "$vivo"
mke2fs -q -t ext4 -b 4096 -d "$vivo" -F "$dir/vivo.ext4" 16384

# A verified graph with eager-only data plus unrelated and linked files.
eager="$dir/eager"
cp -a "$vivo" "$eager"
system="$eager/system"
printf '%s\n' 'ro.vivo.os.build.display.id=OriginOS 5' 'ro.vivo.os.version=15.1' \
    'ro.vivo.os.version.name=PRIVATE' 'sys.boot_completed=1' >> "$system/build.prop"
crypto="$system/apex/com.android.conscrypt/lib64"
mkdir -p "$crypto" "$system/fonts" "$system/usr/hyphen-data"
cp "$dir/javacrypto.elf" "$crypto/libjavacrypto.so"
cp "$dir/jnigraphics.elf" "$system/lib64/libjnigraphics.so"
cp "$dir/preload-edge.elf" "$system/lib64/libpreload_fixture.so"
cp "$dir/media-jni.elf" "$system/lib64/libmedia_jni.so"
cp "$dir/media-edge.elf" "$system/lib64/libmedia_fixture.so"
cp "$dir/soundpool.elf" "$system/lib64/libsoundpool.so"
cp "$dir/effect.elf" "$system/lib64/libaudioeffect_jni.so"
cp "$dir/rtp.elf" "$system/lib64/librtp_jni.so"
cp "$dir/audio-edge.elf" "$system/lib64/libaudio_fixture.so"
classes="$system/etc/preloaded-classes"
printf '%s\n' '# fixture' 'android.os.Parcel' 'android.R$id' '[B' '[Landroid.net.Uri;' > "$classes"
for jar in android.hidl.base-V1.0-java android.hidl.manager-V1.0-java android.test.base org.apache.http.legacy unused; do
    cp "$system/framework/framework.jar" "$system/framework/$jar.jar"
done
cp "$system/framework/framework.jar" "$eager/system_ext/framework/androidx.window.extensions.jar"
ln -s /outside/private "$eager/system_ext/framework/androidx.window.sidecar.jar"
printf '<familyset/>' > "$system/etc/fonts.xml"
cp "$system/etc/fonts.xml" "$system/etc/font_fallback.xml"
printf 'test' > "$system/fonts/Example-Regular.ttf"
printf 'test' > "$system/fonts/Fallback.ttc"
printf 'test' > "$system/fonts/never.bin"
ln -s /outside/private "$system/fonts/Linked.otf"
printf 'test' > "$system/usr/hyphen-data/hyph-en-us.hyb"
printf 'test' > "$system/usr/hyphen-data/unrelated.hyb"
mkfs.erofs -zlz4 "$dir/eager.erofs" "$eager"
mke2fs -q -t ext4 -b 4096 -d "$eager" -F "$dir/eager.ext4" 16384
# Two sparse font containers plus the small assets exceed the old 256 MiB
# limit. The stager must stream and verify the full logical files.
for font in LargeA LargeB; do
    printf '%s' "$font" > "$system/fonts/$font.ttc"
    truncate -s 128M "$system/fonts/$font.ttc"
done
mke2fs -q -t ext4 -b 4096 -d "$eager" -F "$dir/eager-large.ext4" 98304
rm "$system/fonts/LargeA.ttc" "$system/fonts/LargeB.ttc"
# Exercise missing names, exact sibling aliases and unrelated links.
legacy="$system/etc/fonts.xml"
fallback="$system/etc/font_fallback.xml"
rm "$fallback"
printf '%s\n' '<?xml version="1.0"?>' '<!-- fixture -->' '<familyset version="23"></familyset>' > "$legacy"
mkfs.erofs -zlz4 "$dir/eager-legacy.erofs" "$eager"
mv "$legacy" "$fallback"
mke2fs -q -t ext4 -b 4096 -d "$eager" -F "$dir/eager-fallback.ext4" 16384
ln -s /outside/private "$legacy"
mkfs.erofs -zlz4 "$dir/eager-font-link.erofs" "$eager"
rm "$legacy"
ln -s font_fallback.xml "$legacy"
mkfs.erofs -zlz4 "$dir/eager-font-alias.erofs" "$eager"
rm "$legacy"
ln -s /system/etc/font_fallback.xml "$legacy"
mkfs.erofs -zlz4 "$dir/eager-font-absolute.erofs" "$eager"
rm "$legacy"
ln -s ../etc/font_fallback.xml "$legacy"
mkfs.erofs -zlz4 "$dir/eager-font-traversal.erofs" "$eager"
rm "$legacy"
printf '<other/>' > "$fallback"
mkfs.erofs -zlz4 "$dir/eager-font-other.erofs" "$eager"
ln -s font_fallback.xml "$legacy"
mkfs.erofs -zlz4 "$dir/eager-font-invalid.erofs" "$eager"
rm "$legacy"
printf '<familyset/>' > "$legacy"
cp "$legacy" "$fallback"
rm "$system/lib64/libaudio_fixture.so"
mkfs.erofs -zlz4 "$dir/eager-audio-missing.erofs" "$eager"
cp "$dir/audio-edge.elf" "$system/lib64/libaudio_fixture.so"
cp "$dir/probe.elf" "$system/lib64/libaudioeffect_jni.so"
mkfs.erofs -zlz4 "$dir/eager-effect-program.erofs" "$eager"
cp "$dir/effect.elf" "$system/lib64/libaudioeffect_jni.so"
rm "$system/lib64/libsoundpool.so" "$system/lib64/librtp_jni.so"
ln -s /outside/private "$system/lib64/librtp_jni.so"
mkfs.erofs -zlz4 "$dir/eager-rtp-link.erofs" "$eager"
rm "$system/lib64/librtp_jni.so"
cp "$dir/soundpool.elf" "$system/lib64/libsoundpool.so"
cp "$dir/rtp.elf" "$system/lib64/librtp_jni.so"
rm "$system/lib64/libmedia_fixture.so"
mkfs.erofs -zlz4 "$dir/eager-media-missing.erofs" "$eager"
cp "$dir/media-edge.elf" "$system/lib64/libmedia_fixture.so"
cp "$dir/probe.elf" "$system/lib64/libmedia_jni.so"
mkfs.erofs -zlz4 "$dir/eager-media-program.erofs" "$eager"
rm "$system/lib64/libmedia_jni.so"
ln -s /outside/private "$system/lib64/libmedia_jni.so"
mkfs.erofs -zlz4 "$dir/eager-media-link.erofs" "$eager"
rm "$system/lib64/libmedia_jni.so"
cp "$dir/media-jni.elf" "$system/lib64/libmedia_jni.so"
rm "$system/lib64/libpreload_fixture.so"
mkfs.erofs -zlz4 "$dir/eager-missing-edge.erofs" "$eager"
cp "$dir/preload-edge.elf" "$system/lib64/libpreload_fixture.so"
cp "$dir/probe.elf" "$system/lib64/libjnigraphics.so"
mkfs.erofs -zlz4 "$dir/eager-program.erofs" "$eager"
cp "$dir/jnigraphics.elf" "$system/lib64/libjnigraphics.so"
mv "$crypto/libjavacrypto.so" "$system/lib64/"
mkfs.erofs -zlz4 "$dir/eager-crypto.erofs" "$eager"
rm "$classes"
ln -s /outside/private "$classes"
mkfs.erofs -zlz4 "$dir/eager-link.erofs" "$eager"

cp "$dir/vivo-linked.elf" "$vivo/system/bin/app_process64"
mkfs.erofs -zlz4 "$dir/vivo-linked.erofs" "$vivo"
cp "$stats/system/bin/app_process64" "$vivo/system/bin/app_process64"
rm "$dep"
mkfs.erofs -zlz4 "$dir/vivo-missing-edge.erofs" "$vivo"
cp "$dir/vivo-dep.elf" "$dep"
cp "$dir/vivo-runtime.elf" "$extlib"
mkfs.erofs -zlz4 "$dir/vivo-extension.erofs" "$vivo/system_ext"
printf '\076\000' | dd of="$syslib" bs=1 seek=18 conv=notrunc status=none
mkfs.erofs -zlz4 "$dir/vivo-wrong-abi.erofs" "$vivo"
cp "$dir/probe.elf" "$syslib"
mkfs.erofs -zlz4 "$dir/vivo-program.erofs" "$vivo"
rm "$syslib"
ln -s /system_ext/lib64/libvivo_runtime.so "$syslib"
mkfs.erofs -zlz4 "$dir/vivo-ext.erofs" "$vivo"
rm "$extlib"
ln -s /outside/private "$extlib"
mkfs.erofs -zlz4 "$dir/vivo-links.erofs" "$vivo"

rm "$stats_module.apex"
cp -a "$dir/stats-jni" "$stats_module"
rm "$stats_module/etc/classpaths/bootclasspath.pb"
mkfs.erofs -zlz4 "$dir/stats-jni-inactive.erofs" "$stats"
cp "$dir/stats-system-fragment/etc/classpaths/bootclasspath.pb" "$stats/system/etc/classpaths/"
mkfs.erofs -zlz4 "$dir/stats-jni-system.erofs" "$stats"
rm "$stats/system/lib64/libstats_fixture.so"
mkfs.erofs -zlz4 "$dir/stats-jni-missing-edge.erofs" "$stats"
cp "$dir/libstats_fixture.so" "$stats/system/lib64/"
statslib="$stats_module/lib64/libstats_jni.so"
# A platform copy must never rescue an invalid or absent JNI root in the APEX.
cp "$statslib" "$stats/system/lib64/"
printf '\076\000' | dd of="$statslib" bs=1 seek=18 conv=notrunc status=none
mkfs.erofs -zlz4 "$dir/stats-jni-wrong-abi.erofs" "$stats"
cp "$dir/probe.elf" "$statslib"
mkfs.erofs -zlz4 "$dir/stats-jni-program.erofs" "$stats"
rm "$statslib"
mkfs.erofs -zlz4 "$dir/stats-jni-missing.erofs" "$stats"
ln -s /system/lib64/libstats_jni.so "$statslib"
mkfs.erofs -zlz4 "$dir/stats-jni-symlink.erofs" "$stats"

# A system fragment can also supply the JAR. Ignore an inactive sibling.
rm "$module/etc/classpaths/bootclasspath.pb"
cp "$dir/t-system/etc/classpaths/bootclasspath.pb" "$network/system/etc/classpaths/"
mkfs.erofs -zlz4 "$dir/network-system.erofs" "$network"
rm "$network/system/lib64/libplatform_net.so"
mkfs.erofs -zlz4 "$dir/network-missing.erofs" "$network"
cp "$dir/libplatform_net.so" "$network/system/lib64/"
rootlib="$module/lib64/libframework-connectivity-tiramisu-jni.so"
cp "$rootlib" "$network/system/lib64/"
printf '\076\000' | dd of="$rootlib" bs=1 seek=18 conv=notrunc status=none
mkfs.erofs -zlz4 "$dir/network-wrong-abi.erofs" "$network"
rm "$rootlib"
ln -s "/system/lib64/libframework-connectivity-tiramisu-jni.so" "$rootlib"
mkfs.erofs -zlz4 "$dir/network-symlink.erofs" "$network"

# Change only the service's ELF record and its boot-time runtime. Keep the
# ordinary runtime APEX present to catch accidental fallback to its libc.
boot="$dir/manager"
cp -a "$dir/modules" "$boot"
cp "$dir/manager.elf" "$boot/system/bin/servicemanager"
cp -a "$dir/boot-bin" "$boot/system/bin/bootstrap"
cp -a "$dir/boot-lib" "$boot/system/lib64/bootstrap"
mkfs.erofs -zlz4 "$dir/manager.erofs" "$boot"
mke2fs -q -t ext4 -b 4096 -d "$boot" -F "$dir/manager.ext4" 16384
cp "$dir/bad-linker.elf" "$boot/system/bin/bootstrap/linker64"
mkfs.erofs -zlz4 "$dir/manager-bad-linker.erofs" "$boot"
cp "$dir/boot-bin/linker64" "$boot/system/bin/bootstrap/linker64"
mv "$boot/system/lib64/bootstrap/libc.so" "$dir/unused-libc.so"
mkfs.erofs -zlz4 "$dir/manager-missing-libc.erofs" "$boot"
ln -s /apex/com.android.runtime/lib64/bionic/libc.so "$boot/system/lib64/bootstrap/libc.so"
mkfs.erofs -zlz4 "$dir/manager-symlink.erofs" "$boot"

# Keep the original fixtures intact. Use only generated test files.
for variant in system alias missing ambiguous wrong-name symlink wrong-abi; do
    trial="$dir/case-$variant"
    cp -a "$dir/modules" "$trial"
    apex="$trial/system/apex"
    module="$apex/com.android.os.statsd"
    mv "$module.apex" "$dir/unused-$variant.apex"
    case "$variant" in
        system) cp "$dir/stats/lib64/"libstats*.so "$trial/system/lib64/" ;;
        alias) cp "$dir/stats.capex" "$apex/com.google.android.os.statsd.capex"
               ln -s /apex/com.android.os.statsd/lib64/libstatspull.so "$trial/system/lib64/libstatspull.so" ;;
        missing) : ;;
        ambiguous) cp "$dir/stats.capex" "$module.capex"
                   cp "$dir/unused-$variant.apex" "$module.apex" ;;
        wrong-name) cp "$apex/com.android.runtime.apex" "$module.apex" ;;
        symlink) cp -a "$dir/stats" "$module"
                 mv "$module/lib64/libstatspull.so" "$module/lib64/elsewhere.so"
                 ln -s /outside/private "$module/lib64/libstatspull.so" ;;
        wrong-abi) cp -a "$dir/stats" "$module"
                   printf '\076' | dd of="$module/lib64/libstatspull.so" bs=1 seek=18 conv=notrunc status=none ;;
    esac
    mkfs.erofs -zlz4 "$dir/stats-$variant.erofs" "$trial"
done
