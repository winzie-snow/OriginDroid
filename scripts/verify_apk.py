"""Check native selection, Android ARM64 ELF type, notices and absence of guest data."""
import sys
from zipfile import ZipFile
from pathlib import Path

tools = {"origin_engine", "vine_wl", "vine_lmkd", "vine_pulse", "tawcroot", "binderd"}
libraries = {"androidx.graphics.path", "origin_display", "origin_erofs", "ota_zstd", "probe", "vine_vold_shim", "vine_gralloc"}
with ZipFile(sys.argv[1]) as apk:
    entries = apk.namelist()
    manifest = apk.read("AndroidManifest.xml")
    def declares(text):
        return text.encode() in manifest or text.encode("utf-16le") in manifest
    assert declares("dev.winzie.origindroid.runtime.test40")
    assert declares("OriginDroid Test 0.40") and declares("MainActivity")
    assert not any(declares(s) for s in ("android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE", "RepairActivity"))
    libs = {p for p in entries if p.startswith("lib/") and p.endswith(".so")}
    expected = {f"lib/arm64-v8a/lib{name}.so" for name in tools | libraries}
    print("Native payload", sorted(libs))
    assert libs == expected, libs ^ expected
    for entry in libs:
        data = apk.read(entry)
        assert data[:5] == b"\x7fELF\x02" and data[18:20] == b"\xb7\x00", entry
        if Path(entry).stem[3:] in tools:
            assert int.from_bytes(data[24:32], 'little') > 0, entry
    assert not any(p.endswith((".img", ".vrom", ".jks", ".keystore", ".apex", ".capex",
                               "/libstatspull.so", "/libstatssocket.so", "ld.config.txt")) for p in entries)
    for filename in ("LICENSE", "NOTICE.md", "notices/TAWC-MIT.txt", "notices/ZSTD-BSD.txt", "notices/EROFS-MIT.txt", "notices/LZ4-BSD.txt"):
        assert apk.read("assets/licenses/" + Path(filename).name) == Path(filename).read_bytes()
    assert b"Java_dev_winzie_origindroid_OtaZstd_decode" in apk.read("lib/arm64-v8a/libota_zstd.so")
    assert b"Java_dev_winzie_origindroid_ErofsInput_decode" in apk.read("lib/arm64-v8a/liborigin_erofs.so")
    display = apk.read("lib/arm64-v8a/liborigin_display.so")
    for method in (b"attach", b"frames", b"detach"):
        assert b"Java_dev_winzie_origindroid_NativeScreen_" + method in display
    engine = apk.read("lib/arm64-v8a/liborigin_engine.so")
    loader = apk.read("lib/arm64-v8a/libtawcroot.so")
    assert b"--host-user" in loader and b"--service-trial" in loader
    assert b"OD22_MANAGER " in loader
    assert b"sys/fs/selinux/access" in loader
    assert all(s in engine for s in (b"--trial-policy", b"--trial-registry-driver", b"OD23_POLICY",
                                     b"framework-linkerconfig/other-services", b"DENY_FIND", b"OD29_REJECT",
                                     b"u:r:origindroid_reader:s0", b"u:object_r:service_manager_service:s0"))
    assert b"--trial-binderd" in engine and b"--trial-ready" in engine and b"OD22_LISTEN" in engine
    assert not any(p.endswith(("/servicemanager", "/system/bin/service", "/__properties__",
                               "/other-services", "/cmdline", "/plat_service_contexts")) for p in entries)
    binder = apk.read("assets/origin-binder")
    assert b"__system_property_get" in binder and b"read-ready" in binder
    assert b"ro.vivo.os.version" in binder and b"OD38_VIVO_OS" in binder
    assert all(s in binder for s in (b"dalvik.vm.heapsize", b"OD39_HEAP_PROP",
                                     b"check-media-jni", b"libmedia_jni.so", b"OD39_MEDIA"))
    assert all(s in binder for s in (b"check-soundpool", b"libsoundpool.so", b"OD40_SOUNDPOOL",
                                     b"check-audioeffect-jni", b"libaudioeffect_jni.so", b"OD40_EFFECT",
                                     b"check-rtp-jni", b"librtp_jni.so", b"OD40_RTP"))
    assert all(s in binder for s in (b"check-graphics", b"libdl.so", b"dlopen", b"dlsym", b"libandroid.so",
                                     b"AHardwareBuffer_fromHardwareBuffer", b"AHardwareBuffer_toHardwareBuffer",
                                     b"ANativeWindow_fromSurface", b"OD28_GRAPHICS"))
    assert all(s in binder for s in (b"check-connectivity", b"libdl_android.so", b"android_get_exported_namespace",
                                     b"com_android_tethering", b"android_dlopen_ext", b"dladdr", b"JNI_OnLoad",
                                     b"/apex/com.android.tethering/lib64/libframework-connectivity-tiramisu-jni.so",
                                     b"OD30_CONNECTIVITY"))
    assert all(s in binder for s in (b"check-statsd", b"com_android_os_statsd", b"OD33_STATSD",
                                     b"/apex/com.android.os.statsd/lib64/libstats_jni.so"))
    assert all(s in binder for s in (b"check-conscrypt", b"com_android_conscrypt", b"libjavacrypto.so",
                                     b"/apex/com.android.conscrypt/lib64/libjavacrypto.so", b"OD35_CONSCRYPT"))
    assert all(s in binder for s in (b"check-art-plugin", b"libadbconnection.so", b"ArtPlugin_Initialize",
                                     b"ArtPlugin_Deinitialize", b"adbconnection_client_new",
                                     b"OD32_PLUGIN", b"OD32_CLIENT"))
    assert b"libadbconnection_client.so" not in binder  # never dlopen the client as a separate root
    assert all(s in binder for s in (b"check-vivo-runtime", b"libvivo_runtime.so", b"dl_iterate_phdr",
                                     b"OD34_VIVO", b"JNI_OnLoad"))
    assert 128 <= len(binder) <= 1048576 and binder[:6] == b"\x7fELF\x02\x01"
    assert binder[16:20] == b"\x03\x00\xb7\x00" and int.from_bytes(binder[24:32], 'little') > 0
    assert all(s in binder for s in (b"/system/bin/linker64", b"libc.so", b"OD20_REPLY",
                                     b"OD20_INTERFACE android.os.IServiceManager"))
    supervisor = apk.read("assets/origin-zygote")
    assert 128 <= len(supervisor) <= 1048576 and supervisor[:6] == b"\x7fELF\x02\x01"
    assert supervisor[16:20] == b"\x03\x00\xb7\x00" and int.from_bytes(supervisor[24:32], "little") > 0
    assert all(s in supervisor for s in (b"/system/bin/linker64", b"libc.so", b"/system/bin/app_process64",
        b"-Xzygote", b"--zygote", b"--socket-name=zygote", b"--enable-lazy-preload", b"ANDROID_SOCKET_zygote",
        b"ANDROID_SOCKET_usap_pool_primary", b"getsockopt", b"waitpid", b"OD31_BOUND", b"OD31_PRIMARY",
        b"OD31_POOL", b"OD31_STABLE", b"OD31_REAPED"))
    assert all(s in supervisor for s in (b"--eager-preload", b"OD35_EAGER", b"OD35_CLASSES", b"OD35_RESOURCES",
        b"inotify_init1", b"inotify_add_watch", b"/system/etc/preloaded-classes", b"/system/framework/framework-res.apk"))
    assert not any(s in supervisor for s in (b"--start-system-server", b"/system/bin/init", b"/system/bin/sh",
                                             b"\x00listen\x00", b"\x00connect\x00", b"\x00accept\x00"))
    probe = apk.read("assets/origin-probe.dex")
    assert 112 <= len(probe) <= 65536 and probe.startswith(b"dex\n")
    assert all(s in probe for s in (b"LOriginProbe;", b"OD16_ENTER", b"OD16_OK", b"java.vm.name", b"os.arch"))
    assert all(s in probe for s in (b"LOriginFramework;", b"OD24_ENTER", b"OD24_FRAMEWORK", b"OD24_PARCEL",
                                    b"/system/lib64/libandroid.so", b"OD24_MAPPINGS", b"OD24_TRACE", b"android.os.Trace", b"isEnabled",
                                    b"OD24_OK", b"checkService", b"pingBinder", b"com.android.internal.os.ZygoteInit"))
    assert all(s in probe for s in (b"--check-preload", b"OD37_ICU", b"OD37_TYPEFACE",
                                    b"OD39_HEAP_MAX", b"maxMemory",
                                    b"OD40_FONT_XML", b"/system/etc/fonts.xml", b"/system/etc/font_fallback.xml",
                                    b"OD40_CLASSES", b"android.media.SoundPool", b"android.media.audiofx.AudioEffect",
                                    b"android.net.rtp.RtpStream",
                                    b"EMPTY_NUMBER", b"Ljava/lang/NumberFormatException;",
                                    b"android.icu.util.ULocale", b"addLikelySubtags", b"android.graphics.Typeface"))
    assert b"--check-preload" not in supervisor and b"OD40_" not in supervisor
    dex = [apk.read(p) for p in entries if p.startswith("classes") and p.endswith(".dex")]
    assert not any(b"text assets exceed 256 MiB" in part for part in dex)
    assert not any(b"LOriginProbe;" in part or b"LOriginFramework;" in part for part in dex)
    assert not any(n.split("/")[-1] in ("adb", "adbd", "libadbconnection.so", "libadbconnection_client.so",
                                       "statsd", "libstats_jni.so", "framework-statsd.jar", "libvivo_runtime.so",
                                       "preloaded-classes", "framework-res.apk", "libjnigraphics.so", "libjavacrypto.so",
                                       "libmedia_jni.so", "libmedia_fixture.so",
                                       "libsoundpool.so", "libaudioeffect_jni.so", "librtp_jni.so", "libaudio_fixture.so",
                                       "font_fallback.xml", "fonts.xml", "libpreload_fixture.so",
                                       "app_process64", "framework.jar", "libandroid_runtime.so", "libandroid.so",
                                       "libframework-connectivity-tiramisu-jni.so", "libframework-connectivity-jni.so",
                                       "framework-connectivity.jar", "framework-connectivity-t.jar")
                   for n in entries)
    for marker in (b"Run ARM64 test", b"Run ART test", b"/apex/com.android.art/bin/dalvikvm64",
                   b"Run Binder test", b"/system/bin/servicemanager", b"/system/bin/origin-binder",
                   b"Run framework test", b"/system/bin/app_process64", b"Framework test passed",
                   b"Run Zygote test", b"/system/bin/origin-zygote", b"Zygote listener test passed",
                   b"Run preload test", b"--eager-preload", b"Zygote preload test passed", b"OD35_EAGER",
                   b"OD35_CLASSES", b"OD35_RESOURCES", b"/system/etc/preloaded-classes", b"libjnigraphics.so",
                   b"config.disable_renderscript", b"ro.zygote.disable_gl_preload", b"android.test.base.jar",
                   b"text assets verified", b"text storage short by", b"hyphenation files",
                   b"font compatibility copy", b"Zygote font requests", b"Java stack sample", b"i18n packages",
                   b"OD38_VIVO_OS", b"ro.vivo.os.version", b"link to font_fallback.xml", b"empty numeric input",
                   b"dalvik.vm.heapsize", b"256m", b"OD39_HEAP_PROP", b"OD39_HEAP_MAX", b"framework tool Java heap limit",
                   b"check-media-jni", b"/system/lib64/libmedia_jni.so", b"Media JNI lookup", b"OD39_MEDIA",
                   b"check-soundpool", b"/system/lib64/libsoundpool.so", b"OD40_SOUNDPOOL",
                   b"check-audioeffect-jni", b"/system/lib64/libaudioeffect_jni.so", b"OD40_EFFECT",
                   b"check-rtp-jni", b"/system/lib64/librtp_jni.so", b"OD40_RTP",
                   b"OD40_FONT_XML", b"OD40_CLASSES", b"Media classes", b"Font files", b"other system config",
                   b"image link ignored", b"missing libraries", b"uncaught java.lang.OutOfMemoryError",
                   b"--check-preload", b"OD37_ICU", b"OD37_TYPEFACE", b"log.tag.SystemFonts", b"log.tag.Typeface",
                   b"check-conscrypt", b"com_android_conscrypt", b"OD35_CONSCRYPT", b"Conscrypt lookup",
                   b"/apex/com.android.conscrypt/lib64/libjavacrypto.so", b"font_fallback.xml",
                   b"check-art-plugin", b"OD32_PLUGIN", b"OD32_CLIENT", b"ART plugin lookup",
                   b"check-vivo-runtime", b"OD34_VIVO", b"Vivo runtime lookup",
                   b"/system/lib64/libvivo_runtime.so", b"/system_ext/lib64/libvivo_runtime.so",
                   b"listener test incomplete",
                   b"/apex/com.android.art/lib64/libadbconnection.so", b"/apex/com.android.adbd/lib64",
                   b"libadbconnection_client.so", b"Zygote ART client",
                   b"OD31_BOUND", b"OD31_CHILD", b"OD31_PRIMARY", b"OD31_POOL", b"OD31_STABLE", b"OD31_REAPED",
                   b"check-graphics", b"OD28_GRAPHICS", b"OD24_MAPPINGS", b"OD24_TRACE",
                   b"check-connectivity", b"OD30_CONNECTIVITY", b"Connectivity lookup", b"com_android_tethering",
                   b"check-statsd", b"OD33_STATSD", b"StatsD lookup", b"com_android_os_statsd",
                   b"/apex/com.android.os.statsd/javalib/framework-statsd.jar", b"libstats_jni.so", b"StatsD JNI",
                   b"/apex/com.android.tethering/lib64", b"libframework-connectivity-tiramisu-jni.so",
                   b"libframework-connectivity-jni.so", b"framework-connectivity-t.jar",
                   b"DT_NEEDED #", b"dependencies", b"versioned", b"@major.minor[.patch]", b"Checked ARM64 ELF",
                   b"etc/classpaths/bootclasspath.pb", b"framework-linkerconfig",
                   b"/system/bin/service", b"etc/init/servicemanager.rc", b"Guest service list",
                   b"OD22_READ", b"Registry test passed",
                   b"OD23_AV", b"client list and find verified", b"class/service_manager",
                   b"DENY_FIND", b"reader find denied", b"OD29_REJECT", b":/proc/self/cmdline:ro",
                   b"Framework interrupted", b"framework-linkerconfig/other-services",
                   b"Platform labels", b"manager add verified",
                   b"/system/bin/bootstrap/linker64", b"/system/lib64/bootstrap",
                   b"dir.manager = /system/bin", b":/linkerconfig:ro", b"PT_INTERP",
                   b"Guest diagnostics", b"No specific guest error captured", b"no main entry marker received",
                   b"/linkerconfig/ld.config.txt", b"namespace.default.visible = true",
                   b"namespace.com_android_art.link.default.shared_libs =", b"resolved without LD_LIBRARY_PATH",
                   b"/apex/com.android.os.statsd/lib64", b"libstatspull.so", b"libstatssocket.so",
                   b"/apex/com.android.runtime/bin/linker64",
                   b"/apex/com.android.art/lib64/libart.so", b"/system/bin/toybox",
                   b"61d232315ad773bd4820c76c175efe6a61cd8a9a257508db588032be213e15f7"):
        assert any(marker in part for part in dex), marker
    for marker in (b"origin-fd pid=", b"origin-fd.log", b"/proc/self/fdinfo/",
                   b"origin-trace pid=", b"/sys/kernel/tracing/trace_marker",
                   b"/sys/kernel/debug/tracing/trace_marker",
                   b" linkHex=", b" infoHex=", b"scm_rights", b"binder_rights"):
        assert marker in loader and b"/origin-fd.log" in engine, marker
    for required in (b"libtawcroot.so", b"libbinderd.so", b"libvine_wl.so", b"/system/bin/logcat",
                     b"/system/bin/init", b"/run/user/1000/origin.log"):
        assert required in engine, required
    for forbidden in (b"/system/bin/su\x00", b"/system/xbin/su\x00", b"qemu-system", b"/dev/kvm"):
        assert forbidden not in engine, forbidden
    print("Verified ARM64 engine, display, tools and license notices.")
