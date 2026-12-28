"""Check the preview UI on an already running, disposable Android 15 emulator."""
import os
from pathlib import Path
import re
import subprocess
import time
from xml.etree import ElementTree

PACKAGE = 'dev.winzie.origindroid'
SCREENSHOTS = Path('screenshots')


def adb(*args):
    return subprocess.check_output(['adb', '-e', *args], timeout=45)


def snapshot(page, required):
    labels = set()
    for _ in range(6):
        time.sleep(1)
        try:
            adb('shell', 'uiautomator', 'dump', '/data/local/tmp/origin.xml')
            tree = ElementTree.fromstring(adb('exec-out', 'cat', '/data/local/tmp/origin.xml'))
        except (subprocess.CalledProcessError, ElementTree.ParseError):
            continue
        labels = {n.get('text') for n in tree.iter('node')}
        if set(required) <= labels:
            (SCREENSHOTS / (page + '.png')).write_bytes(adb('exec-out', 'screencap', '-p'))
            print('Verified', page, required, flush=True)
            return tree
    (SCREENSHOTS / (page + '-failed.png')).write_bytes(adb('exec-out', 'screencap', '-p'))
    raise AssertionError(f'Missing labels on {page}: {set(required) - labels}. Visible: {labels}')


def tap(tree, label):
    node = next(n for n in tree.iter('node') if n.get('text') == label)
    left, top, right, bottom = map(int, re.findall(r'\d+', node.get('bounds')))
    adb('shell', 'input', 'tap', str((left + right) // 2), str((top + bottom) // 2))


def main():
    assert os.environ.get('CI') == 'true', 'Use only on a fresh CI emulator'
    assert adb('shell', 'getprop', 'ro.build.version.sdk').strip() == b'35'
    SCREENSHOTS.mkdir(exist_ok=True)
    adb('install', 'app/build/outputs/apk/debug/app-debug.apk')
    adb('shell', 'am', 'start', '-W', '-n', PACKAGE + '/.MainActivity')
    tree = snapshot('device', ['Copy device report', 'Kernel', 'Page size', 'Firmware', 'Containers'])
    tap(tree, 'Firmware')
    tree = snapshot('firmware', ['Choose firmware file', 'Containers'])
    tap(tree, 'Containers')
    tree = snapshot('containers', ['No saved containers', 'Inspect firmware'])
    tap(tree, 'Inspect firmware')
    snapshot('return', ['Choose firmware file'])
    adb('shell', 'am', 'force-stop', PACKAGE)


if __name__ == '__main__':
    main()
