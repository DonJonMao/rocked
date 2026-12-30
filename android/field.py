#!/usr/bin/env python3
"""Local APK inspection, private packaging and explicit adb installation on macOS/Linux."""
import argparse
import collections
import datetime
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

HERE = Path(__file__).resolve().parent
BUNDLE = HERE.name == "docs"
ROOT = HERE.parent if BUNDLE else HERE
VERSION_CODE, VERSION = 7, "0.2.1"
MAC_BUNDLE_NAME = f"Glass3-Mac-{VERSION}-build{VERSION_CODE}-debug"
MIN_SDK = {"glass": 29, "phone": 24}


class CheckFailed(Exception):
    pass


def require(ok, reason):
    if not ok:
        raise CheckFailed(reason)


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1048576), b""):
            h.update(chunk)
    return h.hexdigest()


def tool(name):
    found = shutil.which(name)
    if found:
        return found
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    if not sdk and not BUNDLE and (ROOT / "local.properties").is_file():
        with (ROOT / "local.properties").open(encoding="utf-8") as props:
            sdk = next((s.split("=", 1)[1].strip() for s in props if s.startswith("sdk.dir=")), "")
    sdk = Path(sdk) if sdk else Path.home() / "Library/Android/sdk"
    candidates = sorted(sdk.glob("build-tools/*/" + name), reverse=True)
    for path in [sdk / "platform-tools" / name, *candidates]:
        if path.is_file() and os.access(path, os.X_OK):
            return str(path)
    raise CheckFailed(f"需要 {name}，请检查 JDK、Android SDK Build Tools 和 Platform Tools")


def run(*args, reason, binary=False, timeout=45):
    # Never reproduce adb stderr (serial, paths) or Android resources in logs.
    try:
        result = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired):
        raise CheckFailed(reason) from None
    require(result.returncode == 0, reason)
    return result.stdout if binary else result.stdout.decode("utf-8", errors="replace").strip()


def cert(path, release=False):
    output = run(tool("apksigner"), "verify", "--verbose", "--print-certs", path, reason="签名验证失败")
    matches = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([\da-fA-F]{64})$", output, re.M)
    require(len(matches) == 1, "需要唯一可验证的签名证书")
    require(not (release and "CN=Android Debug" in output), "Release 禁止使用调试证书")
    return matches[0].lower()


def debug_cert():
    home = Path(os.getenv("ANDROID_USER_HOME", str(Path.home() / ".android")))
    raw = run(tool("keytool"), "-exportcert", "-alias", "AndroidDebugKey",
              "-storepass", "android", "-keystore", home / "debug.keystore",
              reason="无法读取本机调试公钥，请用 --cert-sha256 指定预期证书", binary=True)
    return hashlib.sha256(raw).hexdigest()


def source_path(role, variant, allow_unsigned):
    directory = ROOT / f"{role}-app/build/outputs/apk/{variant}"
    metadata = directory / "output-metadata.json"
    require(metadata.is_file(), f"缺少 {variant.title()} 构建记录")
    data = json.loads(metadata.read_text())
    require(data["variantName"] == variant and len(data["elements"]) == 1, "APK 变体或数量不一致")
    name = data["elements"][0]["outputFile"]
    allowed = [f"{role}-app-{variant}.apk"]
    if allow_unsigned:
        allowed.append(f"{role}-app-release-unsigned.apk")
    require(name in allowed, "Release 未签名或构建文件名错误，禁止安装或交付")
    return directory / name


def badging(path):
    text = run(tool("aapt2"), "dump", "badging", path, reason="无法读取 APK 信息")
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", text, re.M)
    require(package, "无法读取 APK 包名或版本")
    return text, package[1], int(package[2]), package[3]


def inspect_apk(role, args):
    variant = args.variant
    record = {}
    if BUNDLE:
        path = ROOT / f"apk/{role}-app-{variant}.apk"
        manifest = json.loads((ROOT / "build.json").read_text())
        record = manifest.get(path.name)
        require(record, f"该交付目录中没有 {role} {variant.title()} APK")
        sums = (ROOT / "SHA256SUMS").read_text().splitlines()
        require(f"{record['sha256']}  apk/{path.name}" in sums, "缺少本包哈希清单")
        expected_catalog = record["catalog"]
    else:
        path = source_path(role, variant, args.allow_unsigned)
        catalog = ROOT.parent / "seed/building4-catalog.json"
        if args.site_catalog:
            with tempfile.TemporaryDirectory() as tmp:
                generated = Path(tmp) / "building4-catalog.json"
                run(sys.executable, ROOT / "build-catalog.py", "--mapping", Path(args.site_catalog).resolve(),
                    "--output", generated, reason="现场台账校验失败")
                expected_catalog = digest(generated)
        else:
            expected_catalog = digest(catalog)
    require(path.is_file() and not path.is_symlink(), "APK 缺失或路径异常")
    apk_hash = digest(path)
    if BUNDLE:
        require(apk_hash == record["sha256"], "APK 摘要与交付清单不符")
    text, package, code, version = badging(path)
    expected_pkg = getattr(args, role + "_package") or record.get("package", f"com.inspection.demo.{role}")
    require(package == expected_pkg and re.fullmatch(r"[a-zA-Z]\w*(?:\.[a-zA-Z]\w*)+", package), "APK 包名不匹配")
    require((code, version) == (VERSION_CODE, VERSION), "APK 版本不符，请重新构建")
    require(("application-debuggable" in text.splitlines()) == (variant == "debug"), "APK 调试属性不匹配")
    require(f"launchable-activity: name='com.inspection.demo.{role}.MainActivity'" in text, "入口与角色不符")
    require(re.search(rf"^(?:minSdkVersion|sdkVersion):'{MIN_SDK[role]}'$", text, re.M)
            and "targetSdkVersion:'34'" in text, "APK SDK 版本不匹配")
    flags = ["BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "NEARBY_WIFI_DEVICES"]
    flags.append("CAMERA" if role == "glass" else "ACCESS_COARSE_LOCATION")
    for permission in flags:
        require("android.permission." + permission in text, f"缺少 {permission} 权限声明")
    with zipfile.ZipFile(path) as apk:
        catalogs = [i for i in apk.infolist() if i.filename == "assets/building4-catalog.json"]
        require(len(catalogs) == 1 and catalogs[0].file_size < 2 * 1024 * 1024, "APK 目录缺失或重复")
        require(hashlib.sha256(apk.read(catalogs[0])).hexdigest() == expected_catalog, "APK 目录与预期摘要不符")
        abis = sorted({n.split("/")[1] for n in apk.namelist() if re.fullmatch(r"lib/[^/]+/[^/]+\.so", n)})
    credentials = False
    if role == "phone":
        dump = run(tool("aapt2"), "dump", "xmltree", path, "--file", "AndroidManifest.xml", reason="无法读取手机入口")
        for item in ("android.intent.action.VIEW", "android.intent.action.SEND", "application/json"):
            require(item in dump, f"手机缺少 {item} 文件导入入口")
        resources = run(tool("aapt2"), "dump", "resources", path, reason="无法判定手机配置")
        credentials = bool(re.search(r'string/inspection_pairing\b[^\n]*\n\s*\(\) "PAIRING_CONFIGURED"', resources))
        if args.phone or args.action == "package-release":
            require(credentials, "双端需要已配置 AK/SK 的私有手机 APK，本机模式可独立运行")
    if path.name.endswith("-unsigned.apk"):
        require(args.allow_unsigned, "Release 未签名")
        try:
            cert(path)
        except CheckFailed as error:
            require(str(error) == "签名验证失败", str(error))
        else:
            raise CheckFailed("标为 unsigned 的文件实际已签名，请检查构建结果")
        signer = "UNSIGNED"
    else:
        signer = cert(path, variant == "release")
        pin = (args.cert_sha256 or record.get("cert", "")).replace(":", "").lower()
        if variant == "debug" and not pin:
            pin = debug_cert()
        require(pin == signer, "签名证书 SHA-256 不符或未提供预期指纹 --cert-sha256")
    info = dict(package=package, code=code, version=version, sha256=apk_hash, cert=signer, catalog=expected_catalog,
                abis=abis, minSdk=MIN_SDK[role], pairingConfigured=credentials)
    if BUNDLE:
        require(info == record, "APK 内容与预检清单不符")
    print(f"{path.name}  {package} {version} ({code}) minSdk {MIN_SDK[role]} ABI {','.join(abis) or '无原生库'}")
    print(f"SHA-256 {apk_hash}\n目录 {expected_catalog}\n证书 {signer}")
    if role == "phone" and not credentials:
        print("手机未配置 AK/SK，仅可主机验证，双端安装已禁用")
    if signer == "UNSIGNED":
        print("Release 未签名，仅用于构建检查，不可交付")
    return path, info


def private_dir(prefix, name):
    parent = Path.home() / ".rocked-inspection" if BUNDLE else ROOT / ".private"
    require(not parent.is_symlink(), "私有目录禁止使用符号链接")
    parent.mkdir(mode=0o700, exist_ok=True)
    parent.chmod(0o700)
    if not name:
        return Path(tempfile.mkdtemp(prefix=prefix + "-", dir=parent))
    require(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*", name), "--out 仅支持私有目录内的新目录名")
    target = parent / name
    require(not target.exists(), "私有输出已存在，禁止覆盖")
    target.mkdir(mode=0o700)
    return target


def bundle_hashes(root):
    rows = []
    for path in sorted(root.rglob("*")):
        name = path.relative_to(root).as_posix()
        if name == "SHA256SUMS" or path.name == ".DS_Store":
            continue
        require(not path.is_symlink(), "交付目录中禁止使用符号链接")
        if path.is_file():
            rows.append(f"{digest(path)}  {name}\n")
    return "".join(rows)


def package(artifacts, args):
    docs = ["field.py", "device-preflight.sh", "field-install.sh", "field-commission.sh",
            "field-diagnostics.sh", "release-check.sh", "FIELD_HANDOFF.md", "SMOKE_TEST.md", "glass-export.py"]
    require(all((ROOT / name).is_file() for name in docs), "缺少随包脚本或说明，请检查源码")
    destination = private_dir(args.variant, args.out)
    (destination / "apk").mkdir()
    (destination / "docs").mkdir()
    records = {}
    for path, info in artifacts.values():
        target = destination / "apk" / path.name
        shutil.copyfile(path, target)
        require(digest(target) == info["sha256"], "复制期间 APK 已变化，停止打包")
        records[target.name] = info
    for name in docs:
        shutil.copy(ROOT / name, destination / "docs" / name)
    (destination / "build.json").write_text(json.dumps(records, indent=2) + "\n")
    launcher = destination / "install-mac.sh"
    launcher.write_text('#!/usr/bin/env bash\nset -euo pipefail\nexec "$(dirname "$0")/docs/field-install.sh" '
                        f'--variant {args.variant} "$@"\n')
    launcher.chmod(0o700)
    (destination / "README.md").write_text(
        f"# 巡检 {VERSION} {args.variant}\n\n"
        "仅限本地授权测试。先核对可信来源提供的 SHA-256、证书指纹和 docs/FIELD_HANDOFF.md。\n\n"
        "在此目录用 `./install-mac.sh --glass SERIAL` 只读预检。明确追加 `--install` 才安装。\n")
    (destination / "SHA256SUMS").write_text(bundle_hashes(destination))
    print(destination)
    return destination


class Device:
    def __init__(self, args, role, artifact):
        self.role = role
        self.apk, self.info = artifact
        self.pkg = self.info["package"]
        self.matches = False
        self.adb = [args.adb or tool("adb"), "-s", getattr(args, role)]

    def command(self, *args, reason="无法读取设备信息，请检查授权"):
        return run(*self.adb, *args, reason=reason, timeout=180)

    def shell(self, *args):
        return self.command("shell", *args)

    def installed_version(self, exact=False):
        listing = self.shell("pm", "list", "packages", "-u", self.pkg)
        require(all(line.startswith("package:") for line in listing.splitlines()), "无法核实已装应用")
        if "package:" + self.pkg not in listing.splitlines():
            require(not exact, "找不到指定已安装应用")
            return None
        paths = self.shell("pm", "path", self.pkg)
        base = [line[8:] for line in paths.splitlines() if line.startswith("package:/") and line.endswith("/base.apk")]
        require(len(base) == 1, "无法确认原安装包，保留数据并停止")
        with tempfile.TemporaryDirectory() as temp:
            previous = Path(temp) / "base.apk"
            self.command("pull", base[0], previous, reason="无法验证已装应用签名，未卸载或清除数据")
            require(cert(previous) == self.info["cert"], "已装应用证书不兼容，请保留原数据")
            _, pkg, version, _ = badging(previous)
            require(pkg == self.pkg, "已装包名不符")
            require(version <= self.info["code"], "禁止降级，请使用同签名更高版本")
            self.matches = digest(previous) == self.info["sha256"]
            if exact:
                require(self.matches, "已安装 APK 与指定变体摘要不符")
        return version

    def check(self, diagnose=False, reuse=False):
        require(self.command("get-state") == "device", "设备不可用或未授权")
        def prop(key):
            return self.shell("getprop", "ro." + key)
        brand, model, device = (prop("product." + k) for k in ("manufacturer", "model", "device"))
        sdk = prop("build.version.sdk")
        abis = prop("product.cpu.abilist").split(",")
        size = self.shell("wm", "size")
        identifiers = " ".join([brand, model, device]).lower()
        is_glass = (("rokid" in identifiers or "rg-glasses" in identifiers)
                    and re.search(r"(?<!\d)480x640(?!\d)", size))
        if self.role == "glass":
            require(is_glass, "眼镜设备角色不符，预期 Rokid Glass 3，请核对实际型号与分辨率")
        else:
            features = self.shell("pm", "list", "features")
            require(not is_glass and "android.hardware.telephony" in features, "手机设备角色不符")
        require(sdk.isdigit() and int(sdk) >= self.info["minSdk"], "设备 API 版本过低")
        require(abis[0] and (not self.info["abis"] or set(abis).intersection(self.info["abis"])), "设备 ABI 不兼容")
        firmware = prop("build.version.incremental")
        # A string containing 'e' is only a clue. Activation and SDK binding
        # must still be verified on-device, even for the recommended OTA.
        print(f"{self.role} 角色已核对，API {sdk}，ABI 已核对。SDK 服务与系统授权待实测。")
        if self.role == "glass":
            # Display only the standard OTA field, never a potentially identifying build string.
            enterprise = re.search(r"\d+\.\d+\.e\d{3}-\d{8}-\d{6}", firmware)
            if enterprise:
                print(f"识别到 OTA 标记 {enterprise[0]}，SDK 2.2.2-E 建议 1.25.e005-20261016-150203 及以上")
            else:
                print("未识别到完整企业 OTA 标记，须核实系统和厂商开放能力。不会变更固件。")
        version = self.installed_version(exact=diagnose)
        print("首装" if version is None else f"同签名，现有版本代码 {version}")
        # Reopening the existing app never stages an APK. Allow synchronization
        # even if this device no longer has room for an upgrade.
        if not diagnose and not (reuse and self.matches):
            space = self.shell("df", "-k", "/data").splitlines()
            values = space[-1].split() if space else []
            require(len(values) >= 5 and values[3].isdigit() and
                    int(values[3]) * 1024 >= self.apk.stat().st_size * 2 + 64 * 1024 * 1024,
                    "可用空间不足或无法确认，保留现有数据")
        self.api = int(sdk)

    def install(self):
        require(digest(self.apk) == self.info["sha256"], "安装前 APK 已变化")
        result = self.command("install", "-r", self.apk, reason="安装失败，请检查系统限制与授权，勿卸载原应用")
        require("Success" in result.splitlines(), "系统未确认安装成功")
        self.installed_version(exact=True)
        print(f"{self.role} 安装后核对包名、签名和 APK 摘要成功，未清除数据。")

    def summary(self):
        # Keep only counts, restricted to a single package process. No raw
        # messages, SSIDs, network dumps, task IDs or serials go to disk.
        counts = None
        try:
            pid = self.shell("pidof", self.pkg)
            if re.fullmatch(r"\d+", pid):
                recent = self.command("logcat", "-d", "-t", "100", "--pid=" + pid, "-v", "brief")
                counts = dict(collections.Counter(re.findall(r"^([IWEF])/", recent, re.M)))
        except CheckFailed:
            pass
        return dict(file=self.apk.name, package=self.pkg, version=self.info["version"], api=self.api,
                    apkSha256=self.info["sha256"], certSha256=self.info["cert"], logPriorities=counts)


def main():
    parser = argparse.ArgumentParser(description="Glass 3 APK 校验与安装。默认只读，--install 且显式指定设备时才安装。",
                                     allow_abbrev=False)
    parser.add_argument("action", choices=["device-preflight", "field-install", "field-commission",
                                           "field-diagnostics", "sync-candidate", "release-check", "package-release"])
    parser.add_argument("--variant", choices=["debug", "release"])
    parser.add_argument("--glass", metavar="SERIAL")
    parser.add_argument("--phone", metavar="SERIAL", help="指定后进入双设备模式")
    parser.add_argument("--adb", metavar="PATH")
    parser.add_argument("--install", action="store_true", help="核对通过后执行 adb install -r")
    parser.add_argument("--reuse-installed", action="store_true", help="精确匹配时跳过重装，没有 --install 时要求匹配")
    parser.add_argument("--require-device", action="store_true")
    parser.add_argument("--require-release", action="store_true")
    parser.add_argument("--require-signed", action="store_true")
    parser.add_argument("--allow-unsigned", action="store_true", help="仅用于主机检查，明确标记未签名")
    parser.add_argument("--glass-only", action="store_true", help="仅打包或检查眼镜 APK")
    parser.add_argument("--cert-sha256", help="预期签名证书 SHA-256")
    parser.add_argument("--glass-package")
    parser.add_argument("--phone-package")
    parser.add_argument("--out", help="仅支持 .private 下的新目录名")
    parser.add_argument("--site-catalog", metavar="FILE", help="受控台账构建使用的原始配置")
    parser.add_argument("--field-config", metavar="FILE", help="仅限私有 Release 构建")
    parser.add_argument("--skip-build", action="store_true")
    args = parser.parse_args()
    packaging = args.action in ("package-release", "sync-candidate")
    release = args.action in ("package-release", "release-check") or args.require_release
    if release:
        require(args.variant in (None, "release"), "变体冲突")
        args.variant = "release"
    args.variant = args.variant or "debug"
    require(not args.install or args.action in ("field-install", "field-commission"), "此脚本禁止安装")
    require(not args.reuse_installed or (args.action == "field-install" and args.glass),
            "--reuse-installed 仅用于 field-install，须指定 --glass")
    require(not args.allow_unsigned or
            (args.action == "release-check" and not args.require_signed and not BUNDLE and not args.glass),
            "仅源码 Release 检查可检查未签名构建")
    require(not args.field_config or args.action == "package-release", "只能在正式打包时指定私有配置")
    require(not args.phone or (args.glass and args.glass != args.phone and not args.glass_only), "指定不同的手机和眼镜")
    require(not (args.install or args.require_device or args.action == "field-diagnostics") or args.glass,
            "必须显式指定 --glass SERIAL")
    require(not packaging or (not BUNDLE and not args.glass), "打包仅用于源码构建，不连接设备")
    require(not args.out or re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*", args.out), "--out 仅支持私有目录内的新目录名")
    both = args.phone or ((packaging or (args.action == "release-check" and not args.glass)) and not args.glass_only)
    roles = ["glass", "phone"] if both else ["glass"]
    if args.action == "package-release" and not args.skip_build:
        require(args.cert_sha256, "请先指定独立核实的 Release 证书 --cert-sha256")
        command = [ROOT / "gradlew", "-p", ROOT, "--console=plain", *(f":{role}-app:assembleRelease" for role in roles)]
        for key, value in [("fieldConfig", args.field_config), ("siteCatalog", args.site_catalog)]:
            if value:
                command.append(f"-P{key}={Path(value).resolve()}")
        run(*command, reason="Release 构建失败，请在本机检查配置", timeout=1800)
    if BUNDLE:
        manifest = ROOT / "SHA256SUMS"
        require(not manifest.is_symlink() and manifest.read_text() == bundle_hashes(ROOT),
                "交付文件摘要或清单不符，请重新解压到新目录")
    artifacts = {role: inspect_apk(role, args) for role in roles}
    if both:
        require(artifacts["glass"][1]["package"] != artifacts["phone"][1]["package"], "两个角色不能共用包名")
    if packaging:
        package(artifacts, args)
        return
    if not args.glass:
        print("仅检查所选 APK，未访问设备")
        return
    devices = [Device(args, role, artifact) for role, artifact in artifacts.items()]
    for device in devices:
        device.check(diagnose=args.action == "field-diagnostics" or (args.reuse_installed and not args.install),
                     reuse=args.reuse_installed)
    if args.install:
        for device in devices:
            if args.reuse_installed and device.matches:
                print(f"{device.role} 已安装相同 APK，跳过安装，保留当前会话。")
            else:
                device.install()
    if args.action == "field-diagnostics" or (args.action == "field-commission" and args.install):
        target = private_dir("diagnostics", args.out)
        summary = {"variant": args.variant, "created": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                   "apps": {d.role: d.summary() for d in devices}}
        (target / "artifacts.json").write_text(json.dumps(summary, indent=2) + "\n")
        print(target)
    elif not args.install:
        print("预检完成，未安装")


if __name__ == "__main__":
    os.umask(0o077)
    if not os.environ.get("JAVA_HOME") and Path("/opt/homebrew/opt/openjdk@17/bin/java").exists():
        os.environ["JAVA_HOME"] = "/opt/homebrew/opt/openjdk@17"
    if os.environ.get("JAVA_HOME"):
        os.environ["PATH"] = str(Path(os.environ["JAVA_HOME"]) / "bin") + os.pathsep + os.environ["PATH"]
    try:
        main()
    except CheckFailed as error:
        sys.exit(str(error))
    except (ValueError, OSError, KeyError, TypeError, zipfile.BadZipFile):
        sys.exit("文件或清单无效，请检查来源、文件权限和剩余空间")
