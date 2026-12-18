#!/usr/bin/env python3
import os, sys, shutil
from pathlib import Path

serial, action, *args = sys.argv[2:]
role = {"fixture-101": "glass", "fixture-202": "phone", "denied": "glass"}[serial]
assert sys.argv[1] == "-s"
work = Path(os.environ["SMOKE_ROOT"])
installed = work / role
scenario = os.environ.get("SCENARIO", "")
with (work / "invocations").open("a") as out:
    print(role, action, *args, file=out)

if action == "get-state":
    print("unauthorized" if serial == "denied" else "device")
elif action == "shell":
    if args[0] == "getprop":
        print({
            "ro.product.manufacturer": "Rokid" if role == "glass" else "PhoneCo",
            "ro.product.model": "Glass 3" if role == "glass" else "Phone",
            "ro.product.device": "glass3" if role == "glass" else "mobile",
            "ro.build.version.sdk": "27" if scenario == "old" else "33",
            "ro.build.version.incremental": "1.25.e005-20261016-150203",
            "ro.product.cpu.abilist": "mips" if scenario == "wrongabi" else "arm64-v8a,armeabi-v7a",
        }[args[1]])
    elif args == ["wm","size"]: print("Physical size: 480x640" if role == "glass" else "Physical size: 1080x2400")
    elif args == ["pm","list","features"]: print("feature:android.hardware.telephony" if role == "phone" else "feature:android.hardware.camera")
    elif args[:4] == ["pm", "list", "packages", "-u"]:
        if installed.exists(): print("package:" + args[4])
    elif args[:2] == ["pm","path"]:
        if installed.exists(): print("package:/data/app/test/base.apk")
    elif args == ["df","-k","/data"]:
        print("Filesystem 1K-blocks Used Available Use% Mounted on")
        print("/dev/block/test 999999 1111", 12 if scenario == "full" else 998888, "1% /data")
    elif args[0] == "pidof": print("123")
    else: sys.exit(2)
elif action == "pull":
    assert args[0] == "/data/app/test/base.apk"
    shutil.copyfile(installed, args[1])
elif action == "install":
    assert len(args) == 2 and args[0] == "-r"
    variant = "release" if scenario == "release" else "debug"
    assert Path(args[1]).name == role + "-app-" + variant + ".apk"
    shutil.copyfile(args[1], installed)
    print("Success")
elif action == "logcat":
    assert "--pid=123" in args
    print("E/inspection(  123): SECRET_TOKEN SSID fixture-101 99:99:99:99:99:99")
else: sys.exit(2)
