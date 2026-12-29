"""Only synthetic inputs. No images, network, ADB or runtime involved."""
import hashlib
import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import zipfile

from tools import prepare_waydroid13 as prep


class GuestKit(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.output = self.folder / prep.OUTPUT
        self.images = {key: bytes(1080) + b"\x53\xef" + key.encode() for key in prep.PACKAGES}
        self.paths = {}
        for key, data in self.images.items():
            self.paths[key] = self.folder / (key + ".zip")
            with zipfile.ZipFile(self.paths[key], "w", zipfile.ZIP_DEFLATED) as z:
                z.writestr(key, data)

    def package(self):
        path = self.paths["system.img"]
        blob = path.read_bytes()
        return "https://example.invalid/" + path.name + "/download", len(blob), hashlib.sha256(blob).hexdigest()

    def test_rootless_package(self):
        (self.folder / "ramdisk.img").write_bytes(b"must never enter the package")
        prep.pack(self.paths, self.output)
        with zipfile.ZipFile(self.output) as z:
            self.assertEqual(sorted(z.namelist()), ["manifest.json", "system.img", "vendor.img"])
            m = json.loads(z.read("manifest.json"))
            self.assertEqual(m["supportedAbis"], ["arm64-v8a"])
            self.assertEqual((m["kind"], m["apiLevel"], m["androidVersion"]), ("waydroid", 33, "13"))
            self.assertFalse(m["has32BitSupport"])
            for name, data in self.images.items():
                self.assertEqual(z.read(name), data)
                self.assertEqual(m["sha256"][name], hashlib.sha256(data).hexdigest())

    def test_rejects_ramdisk(self):
        with zipfile.ZipFile(self.paths['vendor.img'], 'a') as z:
            z.writestr('ramdisk.img', b'x')
        with self.assertRaises(ValueError):
            prep.pack(self.paths, self.output)
        self.assertFalse(self.output.exists())

    def test_invalid_image(self):
        with zipfile.ZipFile(self.paths['vendor.img'], 'w') as z:
            z.writestr('vendor.img', bytes(4096))
        with self.assertRaises(ValueError):
            prep.pack(self.paths, self.output)
        self.assertFalse(self.output.exists())

    def test_preserves_existing_guest(self):
        self.output.write_bytes(b"existing")
        with self.assertRaises(FileExistsError):
            prep.pack(self.paths, self.output)
        self.assertEqual(self.output.read_bytes(), b"existing")

    def test_cached_checksum(self):
        meta = self.package()
        self.assertEqual(prep.get_package(self.folder, meta, True), self.paths["system.img"])
        with self.assertRaises(ValueError):
            prep.get_package(self.folder, (*meta[:2], '0' * 64), True)

    def test_download_and_verify(self):
        meta = self.package()
        path = self.paths["system.img"]
        data = path.read_bytes()
        path.unlink()
        with patch("urllib.request.urlopen") as fetch:
            with self.assertRaises(FileNotFoundError):
                prep.get_package(self.folder, meta, True)
            fetch.assert_not_called()
            stream = io.BytesIO(data)
            stream.geturl = lambda: "https://example.invalid/file.zip"
            fetch.return_value = stream
            self.assertEqual(prep.get_package(self.folder, meta, False).read_bytes(), data)

    def test_size_checks(self):
        for size in (2, 4):
            with self.assertRaises(ValueError):
                prep.copy_and_hash(io.BytesIO(b"abc"), None, size)
