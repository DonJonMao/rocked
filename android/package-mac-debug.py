#!/usr/bin/env python3
"""Build, test and seal an offline Glass 3 demonstration bundle. No adb or field settings."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
from types import SimpleNamespace
import zipfile

import field


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("-I", "--init-script", type=Path, help="Gradle repository initialization")
    parser.add_argument("--cert-sha256", help="Pin an existing Debug certificate for upgrades")
    args = parser.parse_args()
    command = ["./gradlew", "--console=plain"]
    if args.offline:
        command.append("--offline")
    if args.init_script:
        command.extend(("-I", args.init_script.resolve()))
    os.chdir(field.ROOT)
    os.environ.pop("ROCKED_LIVE_TEST", None)
    os.environ.pop("DEVICE_TOKEN", None)
    started = time.time_ns()
    subprocess.run([*command, ":glass-app:assembleDebug", ":glass-app:testDebugUnitTest", "--rerun",
                    "--tests", "*GlassUiTest.offlineChillerUsingOnlyTempleKeysAndRestart"], check=True)
    example = Path("glass-app/build/verification/synthetic.zip")
    field.require(example.is_file() and not example.is_symlink() and example.stat().st_mtime_ns >= started,
                  "缺少本次界面测试生成的合成报告")
    with zipfile.ZipFile(example) as z:
        report = json.loads(z.read("report.json"))
        field.require(report["demo"] is True and report["mode"] == "local" and
                      report["steps"][3]["completion"]["readings"]["value-1"] == "958",
                      "仅允许打包本次测试的演示报告")
    subprocess.run([sys.executable, "glass-export.py", "verify", example], check=True)
    options = SimpleNamespace(variant="debug", allow_unsigned=False, glass_package=None,
                              site_catalog=None, cert_sha256=args.cert_sha256, out=None)
    glass = field.inspect_apk("glass", options)
    root = field.package({"glass": glass}, options)
    samples = root / "samples"
    samples.mkdir()
    shutil.copyfile(example, samples / "synthetic.zip")
    mapping = samples / "site-example.json"
    subprocess.run([sys.executable, "build-catalog.py", "--sample", mapping], check=True)
    subprocess.run([sys.executable, "build-catalog.py", "--mapping", mapping], check=True)
    shutil.copyfile("GLASS3_SDK_NOTES.md", root / "docs/GLASS3_SDK_NOTES.md")
    shutil.copyfile("MAC_FIRST_RUN.md", root / "README.md")
    (root / "SHA256SUMS").write_text(field.bundle_hashes(root))
    subprocess.run([root / "install-mac.sh", "--cert-sha256", glass[1]["cert"]], check=True)
    name = f"Glass3-Mac-{field.VERSION}-debug"
    archive = root.parent / (name + ".zip")
    if archive.exists() or Path(str(archive) + ".sha256").exists():
        archive = root.parent / (name + "-" + root.name + ".zip")
    # Explicit payload list. Never enumerate private siblings or include build/test logs.
    names = ["build.json", "SHA256SUMS", "README.md", "install-mac.sh", "apk/glass-app-debug.apk",
             "samples/synthetic.zip", "samples/site-example.json"]
    names.extend("docs/" + f for f in ("field.py", "device-preflight.sh", "field-install.sh", "field-commission.sh",
                 "field-diagnostics.sh", "release-check.sh", "glass-export.py", "GLASS3_SDK_NOTES.md",
                 "FIELD_HANDOFF.md", "SMOKE_TEST.md"))
    field.require(set(names) == {p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file()},
                  "交付文件清单错误")
    with zipfile.ZipFile(archive, "x", zipfile.ZIP_DEFLATED) as z:
        for filename in sorted(names):
            z.write(root / filename, name + "/" + filename)
    with Path(str(archive) + ".sha256").open("x") as output:
        output.write(f"{field.digest(archive)}  {archive.name}\n")
    print("ZIP SHA-256", field.digest(archive))
    print(archive)


if __name__ == "__main__":
    os.umask(0o077)
    try:
        main()
    except field.CheckFailed as error:
        sys.exit(str(error))
