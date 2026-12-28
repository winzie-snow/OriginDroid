import io
import struct
import unittest
import zipfile
from tempfile import TemporaryDirectory
from pathlib import Path
from OriginDroid import inspect, payload


def fixture(old=False):
    part = b'\x0a\x06system\x3a\x02\x08\x40' + b'\x32\x00' * old
    manifest = b'\x6a' + bytes([len(part)]) + part
    return b'CrAU' + struct.pack('>QQI', 2, len(manifest), 0) + manifest


class TestOTA(unittest.TestCase):
    def test_size(self):
        self.assertEqual(payload(io.BytesIO(fixture()))['system']['bytes'], 64)

    def test_incremental(self):
        self.assertTrue(payload(io.BytesIO(fixture(True)))['system']['references_old_image'])

    def test_bad_magic(self):
        with self.assertRaises(ValueError):
            payload(io.BytesIO(b'junk' * 10))

    def test_truncated(self):
        with self.assertRaises(ValueError):
            payload(io.BytesIO(fixture()[:-1]))

    def test_zip(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / 'ota.zip'
            with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as archive:
                archive.writestr('payload.bin', fixture())
                archive.writestr('META-INF/com/android/metadata', 'post-sdk-level=35')
            report = inspect(path)
            self.assertEqual(report['metadata']['post-sdk-level'], '35')
            self.assertEqual(len(report['warnings']), 1)
            self.assertIn('vendor', report['warnings'][0])
