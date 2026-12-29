"""Check native selection, Android ARM64 ELF type, notices and absence of guest data."""
import sys
from zipfile import ZipFile
from pathlib import Path

tools = {"origin_engine", "vine_wl", "vine_lmkd", "vine_pulse", "tawcroot", "binderd"}
libraries = {"androidx.graphics.path", "origin_display", "probe", "vine_vold_shim", "vine_gralloc"}
with ZipFile(sys.argv[1]) as apk:
    entries = apk.namelist()
    libs = {p for p in entries if p.startswith("lib/") and p.endswith(".so")}
    expected = {f"lib/arm64-v8a/lib{name}.so" for name in tools | libraries}
    print("Native payload", sorted(libs))
    assert libs == expected, libs ^ expected
    for entry in libs:
        data = apk.read(entry)
        assert data[:5] == b"\x7fELF\x02" and data[18:20] == b"\xb7\x00", entry
        if Path(entry).stem[3:] in tools:
            assert int.from_bytes(data[24:32], 'little') > 0, entry
    assert not any(p.endswith((".img", ".vrom", ".jks", ".keystore")) for p in entries)
    for filename in ("LICENSE", "NOTICE.md", "notices/TAWC-MIT.txt"):
        assert apk.read("assets/licenses/" + Path(filename).name) == Path(filename).read_bytes()
    assert b"Java_dev_winzie_origindroid_NativeScreen_attach" in apk.read("lib/arm64-v8a/liborigin_display.so")
    print("Verified ARM64 engine, display, tools and license notices.")
