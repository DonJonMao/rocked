#!/usr/bin/env python3
"""Local round trip for the actual archive emitted by GlassUiTest. No real adb."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile

HERE = Path(__file__).resolve().parent
BUNDLE = HERE / 'glass-app/build/verification/synthetic.zip'
SCRIPT = HERE / 'glass-export.py'
NAME = 'Glass3-abcdef012345.zip'


class ExportSmoke(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.remote = self.root / 'remote.zip'
        self.remote.write_bytes(BUNDLE.read_bytes())
        adb = self.root / 'adb'
        adb.write_text('''#!/usr/bin/env python3
from pathlib import Path
import sys, hashlib, shutil
path = Path("remote.zip")
device = "/sdcard/Download/Glass3/Glass3-abcdef012345.zip"
if sys.argv[1:3] != ["-s", "test-glass"]: sys.exit(1)
args = sys.argv[3:]
if args == ["get-state"]: print("device")
elif args[:2] == ["shell", "getprop"]: print("Rokid Glass 3")
elif args == ["shell", "wm", "size"]: print("Physical size: 480x640")
elif args == ["shell", "sha256sum", device]: print(hashlib.sha256(path.read_bytes()).hexdigest(), device)
elif args[:2] == ["pull", device]: shutil.copy(path, args[2])
elif args == ["shell", "rm", device]: path.unlink()
else: sys.exit(1)
''')
        adb.chmod(0o700)

    def invoke(self, ok=True, name=NAME, options=('--clean',)):
        result = subprocess.run([sys.executable, SCRIPT, 'pull', '--glass', 'test-glass',
                                 '--name', name, *options], cwd=self.root, capture_output=True,
                                env=dict(os.environ, PATH=str(self.root) + os.pathsep + os.environ['PATH']))
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        self.assertEqual(self.remote.exists(), not ok or '--clean' not in options)

    def test_verified_copy_before_cleanup(self):
        self.invoke()
        self.assertEqual((self.root / NAME).read_bytes(), BUNDLE.read_bytes())
        expanded = self.root / NAME[:-4]
        report = json.loads((expanded / 'report.json').read_text())
        self.assertTrue(report['demo'])
        self.assertEqual(report['mode'], 'local')
        row = report['steps'][3]
        self.assertEqual(row['step']['id'], 'chiller-03')
        self.assertEqual(row['completion']['readings']['value-1'], '958')
        self.assertEqual(row['completion']['faultTime'], '03:12')
        self.assertEqual(hashlib.sha256((expanded / 'photos/4-1.png').read_bytes()).hexdigest(),
                         row['photos'][0]['sha256'])

    def test_cleanup_requires_full_flag(self):
        self.invoke(False, options=('--c',))
        self.assertFalse((self.root / NAME).exists())
        self.invoke(options=())
        self.assertEqual(self.remote.read_bytes(), (self.root / NAME).read_bytes())

    def test_invalid_filename_never_issued(self):
        self.invoke(False, '../other.zip')

    def test_local_overwrite_refused(self):
        (self.root / NAME).write_bytes(b'keep')
        self.invoke(False)
        self.assertEqual((self.root / NAME).read_bytes(), b'keep')

    def test_reject_missing_corrupt_extra_and_wrong_step(self):
        for kind in ('missing', 'truncated', 'unclaimed', 'wrong-step'):
            with self.subTest(kind=kind):
                with zipfile.ZipFile(BUNDLE) as z:
                    files = {name: z.read(name) for name in z.namelist()}
                image = 'photos/4-1.png'
                if kind == 'missing':
                    del files[image]
                elif kind == 'truncated':
                    files[image] = files[image][:-1]
                elif kind == 'unclaimed':
                    files['../escape.jpg'] = b'test'
                else:
                    manifest = json.loads(files['manifest.json'])
                    manifest['photos'][0]['stepId'] = 'another-step'
                    files['manifest.json'] = json.dumps(manifest).encode()
                with zipfile.ZipFile(self.remote, 'w') as z:
                    for name, content in files.items():
                        z.writestr(name, content)
                self.invoke(False)
                self.assertFalse((self.root / NAME).exists())


if __name__ == '__main__':
    if sys.argv[1:2] == ['--bundle-root']:
        root = Path(sys.argv[2]).resolve(strict=True)
        del sys.argv[1:3]
        SCRIPT = root / 'docs/glass-export.py'
        BUNDLE = root / 'samples/synthetic.zip'
    unittest.main()
