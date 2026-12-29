#!/usr/bin/env python3
"""Verify a single report or retrieve its user-selected copy from a Glass 3."""
import argparse
from datetime import date
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
import zlib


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


def check_photo(data, photo):
    width, height = photo['width'], photo['height']
    check(type(width) is int and type(height) is int and
          1 <= width <= 8192 and 1 <= height <= 8192 and width * height <= 16_000_000, '照片尺寸无效')
    if photo['mimeType'] == 'image/png':
        check(data.startswith(b'\x89PNG\r\n\x1a\n\0\0\0\rIHDR') and data.endswith(b'IEND\xaeB\x60\x82') and
              int.from_bytes(data[16:20], 'big') == width and int.from_bytes(data[20:24], 'big') == height,
              'PNG 格式或尺寸不符')
        offset, has_pixels = 8, False
        while offset < len(data):
            end = offset + 8 + int.from_bytes(data[offset:offset + 4], 'big')
            check(end + 4 <= len(data) and
                  zlib.crc32(data[offset + 4:end]) == int.from_bytes(data[end:end + 4], 'big'),
                  'PNG 数据块损坏')
            kind = data[offset + 4:offset + 8]
            has_pixels |= kind == b'IDAT' and end > offset + 8
            if kind == b'IEND':
                check(end == offset + 8 and end + 4 == len(data), 'PNG 结束块错误')
            offset = end + 4
        check(has_pixels and kind == b'IEND', 'PNG 缺少图像或结束块')
    elif photo['mimeType'] == 'image/jpeg':
        check(data.startswith(b'\xff\xd8') and data.endswith(b'\xff\xd9'), 'JPEG 格式错误或文件截断')
    else:
        check(data[:4] == b'RIFF' and data[8:12] == b'WEBP' and
              int.from_bytes(data[4:8], 'little') == len(data) - 8, 'WebP 格式错误或文件截断')


DECIMAL = re.compile(r'[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[Ee][+-]?[0-9]+)?')


def check_step(row, allowed):
    """Apply Glass StepValidator to the saved snapshot, without a network or a server dependency."""
    step, done = row['step'], row['completion']
    result = done.get('result')
    if step['requirements']['resultRequired']:
        check(result is not None, '缺少检查结果')
    elif step['type'] != 'photo_check':
        check(result is None, '本步未配置检查结果')
    if done.get('requestId') is not None:
        check(done['confirmed'] is True, '缺少步骤确认')
    check(result is None or result in allowed, '该模板不支持此检查状态')
    if result not in (None, 'normal'):
        check(isinstance(done.get('note'), str) and done['note'].strip(), '缺少异常说明或停机原因')
    fault = done.get('faultTime')
    if fault not in (None, ''):
        check(result == 'abnormal' and re.fullmatch(r'(?:[01][0-9]|2[0-3]):[0-5][0-9]', fault), '故障时间无效')
    fields, values = step.get('fields', []), done.get('readings', {})
    check(isinstance(values, dict) and values.keys() <= {f['id'] for f in fields}, '存在未定义的读数')
    if result in ('shutdown', 'standby', 'not_applicable'):
        return
    for field in fields:
        raw = values.get(field['id'])
        check(isinstance(raw, str) and raw.strip(), '缺少读数')
        if field['kind'] == 'select':
            check(raw in field['options'], '无效选项')
        if field['kind'] == 'number':
            check(DECIMAL.fullmatch(raw.strip()) and math.isfinite(float(raw)), '需要有限十进制读数')
            value, low, high = float(raw), field.get('min'), field.get('max')
            if result != 'abnormal':
                if low is not None:
                    check(value > low if field.get('minExclusive') else value >= low, '读数低于标准')
                if high is not None:
                    check(value < high if field.get('maxExclusive') else value <= high, '读数超过标准')
        if result != 'abnormal' and field.get('expected') is not None:
            check(raw == field['expected'], '读数与标准不一致')


def check_assignment(report):
    """Check identity and schedule before extraction or optional cleanup."""
    worker, template = report.get('assignee'), report['template']
    check(isinstance(worker, dict) and isinstance(worker.get('id'), str) and
          re.fullmatch('[A-Za-z0-9][A-Za-z0-9._-]{0,127}', worker['id']) and
          isinstance(worker.get('name'), str) and worker['name'].strip(), '执行人编号或姓名缺失')
    slots = template.get('timeSlots', [])
    check(isinstance(slots, list), '模板时段格式错误')
    schedule = report.get('schedule')
    # Generic v1 cabinets may legitimately have no roster.
    if schedule is None and not slots and not template.get('source') and template.get('category') not in ('电气', '暖通'):
        return
    check(isinstance(schedule, dict), '缺少巡检排班，需人工核对原记录')
    day, slot = schedule.get('date'), schedule.get('timeSlot')
    check(isinstance(day, str) and re.fullmatch('[0-9]{4}-[0-9]{2}-[0-9]{2}', day), '巡检日期格式错误')
    try:
        date.fromisoformat(day)
    except ValueError:
        raise ValueError('巡检日期无效') from None
    check(isinstance(slot, str) and re.fullmatch('(?:[01][0-9]|2[0-3]):[0-5][0-9]', slot) and
          (not slots or slot in slots), '巡检时段无效或不属于此模板')
    check(schedule.get('shift') in ('白班', '夜班'), '巡检班次无效')
    engineer = schedule.get('engineer', '')
    check(isinstance(engineer, str) and (not engineer.strip() or
          (template.get('source') or {}).get('page') == 1), '值班工程师信息无效')


LEGACY_NOTICE = '旧版复检缺少补拍清单，仅供人工核对。请对照原单逐项确认，保留眼镜上的原件。'


def check_report(report, *, legacy_review=False):
    check_assignment(report)
    rows = report['steps']
    check(report['status'] == 'completed' and len(rows) ==
          report['totalStepCount'] == report['completedStepCount'] >= 3, '报告尚未完成')
    legacy = 'recheckOf' in report and 'requiredPhotoStepIds' not in report
    if legacy_review:
        check(legacy, '人工核对仅适用于缺少补拍清单的旧版复检包')
    if 'recheckOf' in report or 'requiredPhotoStepIds' in report:
        source, targets = report.get('recheckOf'), report.get('requiredPhotoStepIds')
        check(isinstance(source, str) and re.fullmatch('[A-Za-z0-9][A-Za-z0-9._-]{0,127}', source)
              and source != report['taskId'], '原单编号无效')
        captured = {r['step']['id'] for r in rows if r['photos']}
        if legacy_review:
            check(captured, '旧版复检没有补拍照片，请重新复检')
        else:
            check(isinstance(targets, list) and targets and all(isinstance(t, str) and t.strip() for t in targets)
                  and len(set(targets)) == len(targets), '缺少有效的复检补拍清单，请人工核对旧记录')
            check(set(targets) <= captured, '原单缺图项未补拍')
    check(rows[0]['step']['type'] == 'asset_check' and rows[-1]['step']['type'] == 'review_submit' and
          all(r['step']['type'] == 'photo_check' for r in rows[1:-1]), '报告步骤类型或顺序错误')
    first, last = rows[0]['completion'], rows[-1]['completion']
    check(first['confirmed'] is True and last['confirmed'] is True, '缺少设备或最终核对确认')
    check(isinstance(first.get('assetCode'), str) and first['assetCode'].strip() == report['asset']['code'],
          '核验资产码与报告设备不符')
    template = report['template']
    check(not template.get('assetIds') or report['asset']['id'] in template['assetIds'], '设备不属于巡检模板')
    allowed = {'normal', 'abnormal'}
    if template.get('category') in ('电气', '暖通'):
        allowed.update(('shutdown', 'standby'))
    if template.get('category') == '暖通':
        allowed.add('not_applicable')
    for ordinal, row in enumerate(rows, 1):
        try:
            check_step(row, allowed)
        except ValueError as error:
            raise ValueError(f'第 {ordinal} 项 · {error}') from error
    counts = {'abnormal': 'abnormalStepCount', 'shutdown': 'shutdownStepCount',
              'standby': 'standbyStepCount', 'not_applicable': 'notApplicableStepCount'}
    results = [r['completion'].get('result') for r in rows]
    check(report['flaggedStepCount'] == sum(result in counts for result in results), '报告关注项数不符')
    for result, key in counts.items():
        if key in report:
            check(report[key] == results.count(result), '报告各状态汇总不符')


def verify(path, directory=None, *, legacy_review=False):
    with zipfile.ZipFile(path) as z:
        names = set(z.namelist())
        check(len(names) == len(z.infolist()) and len(names) <= 2048, '重复或过多的文件')
        check(all(0 < f.file_size <= 10 * 1024 * 1024 for f in z.infolist()), '证据文件尺寸异常')
        manifest = json.loads(z.read('manifest.json'))
        data = z.read('report.json')
        report = json.loads(data)
        check(sha(data) == manifest['reportSha256'] and manifest['taskId'] == report['taskId'], '报告摘要或任务编号不符')
        check_report(report, legacy_review=legacy_review)
        dimensions = {}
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
                check_photo(image, photo)
                dimensions[member] = (photo['width'], photo['height'])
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
                    properties = dict(re.findall(rb'pixel(Width|Height): ([1-9]\d*)', sips.stdout))
                    size = tuple(int(properties.get(key, 0)) for key in (b'Width', b'Height'))
                    check(sips.returncode == 0 and size == dimensions[name], 'Mac 无法打开照片或成片尺寸不符')
    if legacy_review:
        if directory:
            (directory / '旧版复检-待人工核对.txt').write_text(LEGACY_NOTICE + '\n', encoding='utf-8')
        print(f'{LEGACY_NOTICE} ZIP SHA-256 {file_sha(path)}')
        return
    print(f'已验证 {len(steps)} 个步骤、{len(ids)} 张照片。ZIP SHA-256 {file_sha(path)}')


def pull(args):
    legacy = getattr(args, 'legacy_review', False)
    check(not (args.clean and legacy), '人工核对时禁止清理原件')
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
        verify(path, Path(tmp) / 'verified', legacy_review=legacy)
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
    mode = get.add_mutually_exclusive_group()
    mode.add_argument('--clean', action='store_true', help='核验成功后只移除所选临时导出件')
    local = commands.add_parser('verify', allow_abbrev=False)
    for sub in (mode, local):
        sub.add_argument('--legacy-review', action='store_true', help=LEGACY_NOTICE)
    local.add_argument('zip', type=Path)
    args = parser.parse_args()
    try:
        if args.operation == 'verify':
            verify(args.zip, legacy_review=args.legacy_review)
        else:
            pull(args)
    except (ValueError, KeyError, TypeError, IndexError, OSError, RuntimeError, zipfile.BadZipFile,
            subprocess.SubprocessError) as exc:
        sys.exit(str(exc) if type(exc) is ValueError else '操作失败，请检查文件完整性、设备授权和存储空间')
