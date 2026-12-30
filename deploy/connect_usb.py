"""Connect a verified Glass 3 employee debug bundle to a local SSH gateway."""
import argparse
import http.client
import json
from pathlib import Path
import re
import signal
import ssl
import subprocess
import sys
import zipfile


def gateway(ca, port):
    connection = http.client.HTTPSConnection("127.0.0.1", port, context=ssl.create_default_context(cafile=ca), timeout=6)
    try:
        connection.request("GET", "/healthz")
        response = connection.getresponse()
        body = json.loads(response.read(1024))
        if response.status != 200 or not isinstance(body, dict) or body.get("status") != "ok":
            raise RuntimeError("请先启动可信的管理通道，未操作眼镜")
    finally:
        connection.close()


def run(*args):
    # ADB diagnostics can contain serial numbers or other applications' data.
    result = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=90)
    if result.returncode:
        raise RuntimeError("ADB 操作失败，请核对唯一的 USB 眼镜、授权、转发端口与连接状态")
    return result.stdout.decode("utf-8", errors="replace").strip()


def destination(adb, port):
    for line in run(*adb, "reverse", "--list").splitlines():
        fields = line.split()
        if len(fields) >= 2 and fields[-2] == port:
            return fields[-1]
    return None


def connect(args):
    bundle = args.bundle.resolve()
    apk = bundle / "apk/glass-app-debug.apk"
    endpoint = f"https://127.0.0.1:{args.forward}/api/inspection".encode()
    with zipfile.ZipFile(apk) as archive:
        if not any(endpoint in archive.read(name) for name in archive.namelist() if name.endswith(".dex")):
            raise RuntimeError("请选择匹配端口的 USB 员工调试包")
    gateway(args.ca, args.forward)
    serial = run(args.adb, "-d", "get-serialno")
    if not serial or serial == "unknown" or len(serial.split()) != 1:
        raise RuntimeError("请仅连接一副已授权 USB 调试的眼镜")
    adb = [args.adb, "-s", serial]
    port = f"tcp:{args.forward}"
    if destination(adb, port) is not None:
        raise RuntimeError("眼镜端口已在使用，已保留原转发，未安装应用")

    # The bundle's canonical installer enforces role, SDK, ABI, version,
    # signature, free space and a byte-for-byte check after installation.
    check = [sys.executable, "-I", "-B", str(bundle / "docs/field.py"), "field-install",
             "--variant", "debug", "--glass-package", args.package, "--glass", serial, "--adb", args.adb,
             "--reuse-installed"]
    if args.cert_sha256:
        check.extend(["--cert-sha256", args.cert_sha256])
    if args.install:
        check.append("--install")
    if subprocess.run(check).returncode:
        raise RuntimeError("交付包或设备核验未通过，未创建转发")

    run(*adb, "reverse", "--no-rebind", port, port)
    try:
        component = args.package + "/com.inspection.demo.glass.MainActivity"
        result = run(*adb, "shell", "am", "start", "-W", "-n", component)
        if "Status: ok" not in result.splitlines():
            raise RuntimeError("眼镜未确认启动，正在断开本次转发")
        input("USB 通道已连接。请在管理台登记终端编号。完成同步后按回车断开本次转发。\n")
    finally:
        # Never remove another operator's existing or replacement mapping.
        if destination(adb, port) == port:
            run(*adb, "reverse", "--remove", port)


def interrupt(*_args):
    raise KeyboardInterrupt


def main():
    parser = argparse.ArgumentParser(description="通过已开启的本机 HTTPS 转发连接 USB 员工眼镜")
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--ca", required=True)
    parser.add_argument("--package", required=True)
    parser.add_argument("--cert-sha256")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--forward", type=int, default=28443)
    parser.add_argument("--install", action="store_true", help="允许首次安装或保留数据升级")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z]\w*(?:\.[a-zA-Z]\w*)+", args.package) or not 1024 <= args.forward <= 65535:
        parser.error("请核对包名与转发端口")
    signal.signal(signal.SIGTERM, interrupt)
    if hasattr(signal, "SIGHUP"):
        signal.signal(signal.SIGHUP, interrupt)
    try:
        connect(args)
    except (KeyboardInterrupt, EOFError):
        print("已结束本次连接。")
    except subprocess.TimeoutExpired:
        raise SystemExit("ADB 响应超时，请检查设备和连接。") from None
    except (OSError, ValueError, http.client.HTTPException, RuntimeError, zipfile.BadZipFile) as exc:
        raise SystemExit(f"连接失败。{exc}") from None


if __name__ == "__main__":
    main()
