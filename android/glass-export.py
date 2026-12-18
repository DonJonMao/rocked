#!/usr/bin/env python3
"""Verify a single report or retrieve its user-selected copy from a Glass 3."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile


def check(test, message):
    if not test:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def file_sha(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def verify(path, directory=None):
    with zipfile.ZipFile(path) as z:
        names = set(z.namelist())
        check(len(names) == len(z.infolist()) and len(names) <= 2048, '重复或过多的文件')
        check(all(0 < f.file_size <= 10 * 1024 * 1024 for f in z.infolist()), '证据文件尺寸异常')
        manifest = json.loads(z.read('manifest.json'))
        data = z.read('report.json')
        report = json.loads(data)
        check(sha(data) == manifest['reportSha256'] and manifest['taskId'] == report['taskId'], '报告摘要或任务编号不符')
        check(report['status'] == 'completed' and len(report['steps']) ==
              report['totalStepCount'] == report['completedStepCount'] > 0, '报告尚未完成')
        expected = []
        ids, steps = set(), set()
        for i, row in enumerate(report['steps'], 1):
            key = row['step']['id']
            record = row['completion']
            check(key not in steps and key == record['expectedStepId'] and record['revision'] == i, '步骤顺序错误')
            steps.add(key)
            check(record['photoIds'] == [p['photoId'] for p in row['photos']], '照片引用不符')
            check(len(row['photos']) >= row['step']['requirements']['minPhotos'], '缺少必拍照片')
            for j, photo in enumerate(row['photos'], 1):
                check(photo['photoId'] not in ids and photo['stepId'] == key, '证据重复或错绑')
                ids.add(photo['photoId'])
                ext = {'image/jpeg': 'jpg', 'image/png': 'png', 'image/webp': 'webp'}[photo['mimeType']]
                member = f'photos/{i}-{j}.{ext}'
                image = z.read(member)
                check(sha(image) == photo['sha256'] and len(image) == photo['sizeBytes'], '照片摘要或大小错误')
                expected.append(dict(path=member, photoId=photo['photoId'], stepId=key,
                                     sha256=sha(image), sizeBytes=len(image)))
        check(manifest['photos'] == expected, '引用清单不匹配')
        check(names == {'manifest.json', 'report.json'} | {p['path'] for p in expected}, '含未声明文件')
        if directory:
            # Write only locally computed paths in a fresh private directory. Never use extractall.
            directory.mkdir(mode=0o700)
            for name in sorted(names):
                target = directory / name
                target.parent.mkdir(exist_ok=True, mode=0o700)
                with target.open('xb') as out:
                    out.write(z.read(name))
                    out.flush()
                    os.fsync(out.fileno())
                if name.startswith('photos/') and sys.platform == 'darwin':
                    sips = subprocess.run(['/usr/bin/sips', '-g', 'pixelWidth', '-g', 'pixelHeight', target],
                                          capture_output=True, timeout=30)
                    check(sips.returncode == 0 and len(re.findall(rb'pixel(?:Width|Height): [1-9]\d*',
                                                                 sips.stdout)) == 2, 'Mac 无法打开照片')
    print(f'已验证 {len(steps)} 个步骤、{len(ids)} 张照片。ZIP SHA-256 {file_sha(path)}')


def pull(args):
    check(re.fullmatch('Glass3-[a-f0-9]{12}\\.zip', args.name), '请输入眼镜显示的完整导出文件名')
    remote = '/sdcard/Download/Glass3/' + args.name
    sdk = os.getenv('ANDROID_HOME') or os.getenv('ANDROID_SDK_ROOT') or str(Path.home() / 'Library/Android/sdk')
    adb = shutil.which('adb') or str(Path(sdk) / 'platform-tools/adb')

    def call(*params):
        r = subprocess.run([adb, '-s', args.glass, *params], capture_output=True, timeout=300)
        check(r.returncode == 0, '设备未授权、导出件不存在或 USB 操作失败')
        return r.stdout.decode().strip()

    check(call('get-state') == 'device', '设备未授权')
    identity = " ".join(call("shell", "getprop", "ro.product." + key) for key in ("manufacturer", "model", "device"))
    check(re.search("rokid|rg-glasses", identity, re.I) and "480x640" in call("shell", "wm", "size"), "无法确认眼镜设备角色")
    dest = Path(args.name)
    unpacked = dest.with_suffix('')
    check(not dest.exists() and not unpacked.exists(), '本机路径已存在，请更换空目录')
    with tempfile.TemporaryDirectory(dir='.') as tmp:
        path = Path(tmp) / args.name
        call('pull', remote, str(path))
        digest = file_sha(path)
        check(call('shell', 'sha256sum', remote).split()[0] == digest, 'USB 副本摘要不符')
        verify(path, Path(tmp) / 'verified')
        os.link(path, dest)
        (Path(tmp) / 'verified').rename(unpacked)
    if args.clean:
        check(call('shell', 'sha256sum', remote).split()[0] == digest, '远端文件已变，取消清理')
        call('shell', 'rm', remote)
        print('已移除眼镜下载目录中的所选副本。应用内原记录保留。')


if __name__ == '__main__':
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='operation', required=True)
    get = commands.add_parser('pull', allow_abbrev=False)
    get.add_argument('--glass', required=True)
    get.add_argument('--name', required=True)
    get.add_argument('--clean', action='store_true', help='核验成功后只移除所选临时导出件')
    local = commands.add_parser('verify')
    local.add_argument('zip', type=Path)
    args = parser.parse_args()
    try:
        if args.operation == 'verify':
            verify(args.zip)
        else:
            pull(args)
    except (ValueError, KeyError, TypeError, IndexError, OSError, RuntimeError, zipfile.BadZipFile,
            subprocess.SubprocessError) as exc:
        sys.exit(str(exc) if type(exc) is ValueError else '操作失败，请检查文件完整性、设备授权和存储空间')
