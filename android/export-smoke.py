#!/usr/bin/env python3
"""Local round trip for the actual archive emitted by GlassUiTest. No real adb."""
import gzip
import hashlib
import json
import os
from pathlib import Path
import runpy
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
        self.new_device()

    def new_device(self):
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

    def test_legacy_manual_review_is_explicit_and_never_cleans(self):
        with zipfile.ZipFile(BUNDLE) as z:
            files = {key: z.read(key) for key in z.namelist()}
        report = json.loads(files['report.json'])
        manifest = json.loads(files['manifest.json'])
        self.invoke(False, options=('--legacy-review',))
        for extra in ({'recheckOf': report['taskId']}, {'recheckOf': 'x y'}, {'requiredPhotoStepIds': []},
                      {'requiredPhotoStepIds': None}, {'assignee': None}, {}):
            with self.subTest(extra=extra):
                files['report.json'] = json.dumps({**report, 'recheckOf': 'parent', **extra}).encode()
                manifest['reportSha256'] = hashlib.sha256(files['report.json']).hexdigest()
                files['manifest.json'] = json.dumps(manifest).encode()
                with zipfile.ZipFile(self.remote, 'w') as z:
                    for key, data in files.items():
                        z.writestr(key, data)
                self.invoke(False)
                self.invoke(False, options=('--legacy-review', '--clean'))
                self.invoke(not extra, options=('--legacy-review',))
        self.assertEqual(self.remote.read_bytes(), (self.root / NAME).read_bytes())
        marker = (self.root / NAME).with_suffix('') / '旧版复检-待人工核对.txt'
        self.assertIn('仅供人工核对', marker.read_text(encoding='utf-8'))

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

    def test_inconsistent_report_cannot_authorize_cleanup_even_with_fresh_hashes(self):
        for kind in ('asset', 'unchecked', 'wrong-order', 'bad-summary', 'self-reference', 'dimensions', 'fake-image',
                     'wrong-owner', 'missing-result', 'unconfirmed-step', 'no-reason', 'normal-958', 'png-crc',
                     'worker', 'empty-name', 'missing-schedule', 'missing-shift', 'invalid-day', 'invalid-slot',
                     'unknown-slot', 'unknown-shift', 'unrelated-retake', 'no-targets'):
            with self.subTest(kind=kind):
                self.new_device()
                with zipfile.ZipFile(BUNDLE) as z:
                    files = {key: z.read(key) for key in z.namelist()}
                report = json.loads(files['report.json'])
                manifest = json.loads(files['manifest.json'])
                done = report['steps'][3]['completion']
                if kind == 'worker':
                    del report['assignee']
                elif kind == 'empty-name':
                    report['assignee']['name'] = '  '
                elif kind == 'missing-schedule':
                    del report['schedule']
                elif kind == 'missing-shift':
                    del report['schedule']['shift']
                elif kind == 'invalid-day':
                    report['schedule']['date'] = '2026-02-29'
                elif kind in ('invalid-slot', 'unknown-slot'):
                    report['schedule']['timeSlot'] = '25:61' if kind == 'invalid-slot' else '13:19'
                elif kind == 'unknown-shift':
                    report['schedule']['shift'] = '未知'
                elif kind in ('unrelated-retake', 'no-targets'):
                    report['recheckOf'] = 'original'
                    if kind == 'unrelated-retake':
                        report['requiredPhotoStepIds'] = ['chiller-01']
                elif kind == 'asset':
                    report['steps'][0]['completion']['assetCode'] = 'unrelated'
                elif kind == 'wrong-owner':
                    report['asset']['id'] = 'outside-this-template'
                elif kind == 'missing-result':
                    del report['steps'][1]['completion']['result']
                elif kind == 'unconfirmed-step':
                    done['confirmed'] = False
                elif kind == 'no-reason':
                    del done['note']
                elif kind == 'normal-958':
                    done['result'] = 'normal'
                    del done['note'], done['faultTime']
                    report['abnormalStepCount'] = report['flaggedStepCount'] = 0
                elif kind == 'unchecked':
                    report['steps'][-1]['completion']['confirmed'] = 'false'
                elif kind == 'wrong-order':
                    report['steps'][1]['step']['type'] = 'review_submit'
                elif kind == 'bad-summary':
                    report['flaggedStepCount'] += 1
                elif kind == 'dimensions':
                    report['steps'][3]['photos'][0]['width'] += 1
                elif kind == 'self-reference':
                    report['recheckOf'] = report['taskId']
                else:
                    image = 'photos/4-1.png'
                    if kind == 'png-crc':
                        data = bytearray(files[image])
                        data[data.index(b'IDAT') + 4] ^= 1
                        files[image] = bytes(data)
                    else:
                        files[image] = b'X' * len(files[image])
                    digest = hashlib.sha256(files[image]).hexdigest()
                    report['steps'][3]['photos'][0]['sha256'] = digest
                    manifest['photos'][0]['sha256'] = digest
                files['report.json'] = json.dumps(report).encode()
                manifest['reportSha256'] = hashlib.sha256(files['report.json']).hexdigest()
                files['manifest.json'] = json.dumps(manifest).encode()
                with zipfile.ZipFile(self.remote, 'w') as z:
                    for key, body in files.items():
                        z.writestr(key, body)
                self.invoke(False)
                self.assertFalse((self.root / NAME).exists())
                self.assertFalse((self.root / NAME[:-4]).exists())

    def test_offline_validator_matches_catalog_and_separate_edges(self):
        # Exercise the exact script selected by --bundle-root, even without a Python venv on the Mac.
        check_report = runpy.run_path(str(SCRIPT))['check_report']
        catalog = json.loads((HERE.parent / 'seed/building4-catalog.json').read_bytes())
        raw = gzip.decompress((HERE / 'protocol/src/test/resources/Glass3_Building4_Cases.json.gz').read_bytes())
        self.assertEqual(hashlib.sha256(raw).hexdigest(), 'c678b3b909d3bb5d6e7175318cb083af6896e648ab3dbbb6bf9d2d497fc3136b')
        cases = json.loads(raw)['cases']
        templates = {t['id']: t for t in catalog['templates']}
        assets = {a['id']: a for a in catalog['assets']}
        normal = {(c['templateId'], c['stepId']): c for c in cases if c['kind'] == 'normal'}

        def validate(case):
            template = templates[case['templateId']].copy()
            asset = assets[template['assetIds'][0]]
            rows = []
            for step in template.pop('steps'):
                done = dict(confirmed=True, readings={}, photoIds=[], revision=len(rows) + 1, expectedStepId=step['id'])
                if step['type'] == 'asset_check':
                    done['assetCode'] = asset['code']
                if step['type'] == 'photo_check':
                    data = case if step['id'] == case['stepId'] else normal[template['id'], step['id']]
                    done.update({k: data[k] for k in ('result', 'note', 'readings', 'faultTime') if k in data})
                rows.append(dict(step=step, completion=done, photos=[]))
            report = dict(status='completed', taskId=case['id'], template=template, asset=asset, steps=rows,
                          assignee={'id': 'worker', 'name': '巡检员'},
                          schedule={'date': '2026-12-28', 'timeSlot': template['timeSlots'][0], 'shift': '白班'},
                          totalStepCount=len(rows), completedStepCount=len(rows), flaggedStepCount=int(case['result'] != 'normal'))
            if case['expectedAccepted']:
                check_report(report)
            else:
                with self.assertRaises(ValueError, msg=case['id']):
                    check_report(report)

        for case in cases:
            validate(case)
        edges = json.loads((HERE.parent / 'tests/fixtures/Glass3_Edges.json').read_bytes())
        for edge in edges:
            tid = next(t for t, step in normal if step == edge['stepId'])
            readings = {'value-1': edge['value']}
            if edge.get('extra'):
                readings['undocumented'] = 'x'
            validate(dict(edge, templateId=tid, readings=readings, result=edge.get('result', 'normal'),
                          expectedAccepted=edge['expected']))
        self.assertEqual((len(cases), len(edges)), (1184, 11))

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
