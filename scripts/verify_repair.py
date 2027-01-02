"""Check the mutually exclusive APKs. The network build must have no guest binaries."""
from pathlib import Path
import sys
from zipfile import ZipFile

with ZipFile(sys.argv[1]) as archive:
    names = archive.namelist()
    native = {n for n in names if n.endswith(".so")}
    assert native == {
        "lib/arm64-v8a/libandroidx.graphics.path.so",
        "lib/arm64-v8a/libota_zstd.so",
    }, native
    assert b"Java_dev_winzie_origindroid_OtaZstd_decode" in archive.read("lib/arm64-v8a/libota_zstd.so")
    manifest = archive.read("AndroidManifest.xml")

    def declared(text):
        return text.encode() in manifest or text.encode("utf-16le") in manifest

    assert "assets/origin-probe.dex" not in names
    assert "assets/origin-binder" not in names
    assert "assets/origin-zygote" not in names
    assert declared("dev.winzie.origindroid.runtime.test12")
    assert declared("OriginDroid Test 0.12")
    assert declared("android.permission.INTERNET")
    assert declared("android.permission.ACCESS_NETWORK_STATE")
    assert declared("RepairActivity") and not declared("MainActivity")
    assert not any(n.endswith((".zip", ".img", ".vrom", ".jks", ".key", ".keystore")) for n in names)
    for name in ("LICENSE", "NOTICE.md", "notices/TAWC-MIT.txt", "notices/ZSTD-BSD.txt"):
        assert archive.read("assets/licenses/" + Path(name).name) == Path(name).read_bytes()
    print("Verified repair-only activity, ARM64 decoder and notices. No guest engine packaged.")
