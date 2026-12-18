#!/usr/bin/env python3
"""Set only an explicit report endpoint in the ignored Android field config."""
import argparse
import os
from pathlib import Path
import re
import stat
import tempfile
from urllib.parse import urlsplit


TARGET = Path(__file__).resolve().parents[1] / "android/inspection.properties"
KEY = b"inspection.syncUrl"


def validate(endpoint):
    # Reject controls before urlsplit can silently normalize them.
    label = r"[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?"
    host = rf"(?:{label}(?:\.{label})*|\[[0-9a-fA-F:.]+\])"
    if re.fullmatch(rf"https://{host}(?::[0-9]{{1,5}})?/api/inspection/reports", endpoint):
        try:
            if urlsplit(endpoint).port != 0:
                return endpoint.encode("ascii")
        except ValueError:
            pass
    raise SystemExit("请指定完整的 HTTPS 地址，路径为 /api/inspection/reports，不能含凭证、查询或片段")


def current():
    try:
        info = TARGET.lstat()
    except FileNotFoundError:
        return None
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
        raise SystemExit("现场配置须为独立的普通文件")
    # Reading can update atime even when the file is unchanged.
    return info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns


def configure(args):
    before = current()
    lines = TARGET.read_bytes().splitlines(keepends=True) if before else []
    index = None
    for i, line in enumerate(lines):
        entry = line.rstrip(b"\r\n").lstrip(b" \t\f")
        if not entry or entry.startswith((b"#", b"!")):
            continue
        key = re.split(rb"[ \t\f:=]", entry, maxsplit=1)[0]
        # Escaped keys or continuations could hide a second Java Properties entry.
        if b"\\" in key or (len(entry) - len(entry.rstrip(b"\\"))) % 2 or key.startswith(b"\xef\xbb\xbf"):
            raise SystemExit("现场配置含转义键、续行或 BOM，请手动检查")
        if key == b"inspection.syncToken":
            raise SystemExit("请先手动移除旧 inspection.syncToken，设备凭证仅在手机端录入")
        if key == KEY:
            if index is not None:
                raise SystemExit("现场配置存在重复的 inspection.syncUrl")
            index = i
            old = re.sub(rb"^[ \t\f]*[=:]?[ \t\f]*", b"", entry[len(KEY):])

    if args.check:
        if index is None:
            raise SystemExit("缺少 inspection.syncUrl，请先明确指定联调端点")
        validate(old.decode("ascii", errors="replace"))
        return

    value = validate(args.endpoint)
    newline = b"\r\n" if lines and lines[0].endswith(b"\r\n") else b"\n"
    entry = KEY + b"=" + value
    if index is None:
        if lines and not lines[-1].endswith((b"\r", b"\n")):
            lines.append(newline)
        lines.append(entry + newline)
    else:
        if old and old != value and not args.replace_url:
            raise SystemExit("已有其他端点，确认替换时请加 --replace-url")
        original = lines[index]
        if old != value:
            lines[index] = entry + original[len(original.rstrip(b"\r\n")):]

    with tempfile.NamedTemporaryFile(dir=TARGET.parent, delete=False) as output:
        path = Path(output.name)
        try:
            output.writelines(lines)
            output.flush()
            os.fsync(output.fileno())
            if before != current():
                raise SystemExit("配置已被其他进程改动，请检查后重试")
            if before:
                os.replace(path, TARGET)
            else:
                os.link(path, TARGET)
        finally:
            path.unlink(missing_ok=True)
    print("已设置 android/inspection.properties 的同步端点。设备凭证仅在手机端录入。")


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--endpoint", metavar="HTTPS_URL")
    action.add_argument("--check", action="store_true", help="仅校验端点，不写入")
    parser.add_argument("--replace-url", action="store_true")
    options = parser.parse_args()
    if options.replace_url and options.check:
        parser.error("--replace-url 仅与 --endpoint 一起使用")
    try:
        configure(options)
    except OSError:
        raise SystemExit("读写现场配置失败，请检查路径、权限和可用空间")
