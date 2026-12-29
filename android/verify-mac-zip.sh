#!/usr/bin/env bash
# Rehearse the exact sealed bundle without probing or installing to a physical device.
set -euo pipefail
umask 077
if [[ "$#" != 4 ]]; then
    echo 'Usage: verify-mac-zip.sh ZIP ZIP_SHA256 PREVIOUS_DEBUG_APK EXPECTED_CERT_SHA256' >&2
    exit 2
fi
archive=$(python3 -c 'import os,sys;print(os.path.abspath(sys.argv[1]))' "$1")
expected=$2
previous=$(python3 -c 'import os,sys;print(os.path.abspath(sys.argv[1]))' "$3")
pin=$4
cd "$(dirname "$0")"
source_dir=$PWD
work=$(mktemp -d "${TMPDIR:-/tmp}/眼镜 交付验收.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
export SMOKE_ROOT="$work"
cp mock-adb.py "$work/adb"
chmod 700 "$work/adb"
export PATH="$work:$PATH"
: > "$work/invocations"
python3 -B - "$archive" "$expected" "$previous" "$pin" <<'PY'
import field
import os
import pathlib
import stat
import sys
import zipfile

archive, expected, previous, pin = sys.argv[1:]
if field.digest(pathlib.Path(archive)) != expected:
    sys.exit("ZIP digest mismatch")
_, package, code, version = field.badging(previous)
if (field.cert(previous) != pin or package != "com.inspection.demo.glass" or
        (code, version) not in {(2, "0.2.0"), (3, "0.2.1"), (4, "0.2.1"), (5, "0.2.1")} or code >= field.VERSION_CODE):
    sys.exit("An independently pinned previous Glass APK is required")
(pathlib.Path(os.environ["SMOKE_ROOT"]) / "previous-code").write_text(str(code))
print("Previous APK SHA-256", field.digest(pathlib.Path(previous)))
with zipfile.ZipFile(archive) as z:
    names = set(z.namelist())
    if len(names) != len(z.infolist()) or z.testzip() is not None:
        sys.exit("Duplicate or damaged payload")
    prefix = field.MAC_BUNDLE_NAME + "/"
    for f in z.infolist():
        path = pathlib.PurePosixPath(f.filename)
        mode = f.external_attr >> 16
        if not f.filename.startswith(prefix) or ".." in path.parts or not stat.S_ISREG(mode):
            sys.exit("Unexpected member or permissions")
        if path.suffix == ".sh" and not mode & stat.S_IXUSR:
            sys.exit("Missing executable bit")
    lines = z.read(prefix + "SHA256SUMS").decode().splitlines()
    files = {prefix + line.split("  ", 1)[1] for line in lines}
    if files != names - {prefix + "SHA256SUMS"} or len(files) != len(lines):
        sys.exit("Partial or duplicated manifest")
    print(f"ZIP verified, {len(files)} manifest entries")
PY
unzip -q "$archive" -d "$work"
cd "$work"/Glass3-Mac-*-debug
shasum -a 256 -c SHA256SUMS
for script in install-mac.sh docs/*.sh; do
    test -x "$script"
    bash -n "$script"
done
python3 docs/glass-export.py verify samples/synthetic.zip
python3 "$source_dir/export-smoke.py" --bundle-root "$PWD" -v
python3 "$source_dir/build-catalog.py" --mapping samples/site-example.json
echo "Simulated ADB only"
./install-mac.sh --cert-sha256 "$pin"
test ! -s "$work/invocations"
args=(--glass fixture-101 --cert-sha256 "$pin" --adb "$work/adb")
./install-mac.sh "${args[@]}"
if grep -q ' install ' "$work/invocations"; then exit 1; fi
./install-mac.sh "${args[@]}" --install
cmp "$work/glass" apk/glass-app-debug.apk
cp "$previous" "$work/glass"
./install-mac.sh "${args[@]}" --install | tee "$work/upgrade"
grep -Fxq "同签名，现有版本代码 $(cat "$work/previous-code")" "$work/upgrade"
cmp "$work/glass" apk/glass-app-debug.apk
test "$(grep -c ' install ' "$work/invocations")" = 2
: > "$work/invocations"
reject() {
    if ./install-mac.sh "${args[@]}" --install >"$work/reject" 2>&1; then
        echo "Expected rejection: $1" >&2
        exit 1
    fi
    grep -F "$1" "$work/reject"
    if grep -q ' install ' "$work/invocations"; then exit 1; fi
}
export REAL_AAPT="$(command -v aapt2)"
cat > "$work/aapt2" <<'PY'
#!/usr/bin/env python3
import os, re, subprocess, sys
raw = subprocess.check_output([os.environ["REAL_AAPT"], *sys.argv[1:]])
if sys.argv[1:3] == ["dump", "badging"] and sys.argv[3].endswith("/base.apk"):
    raw = re.sub(rb"versionCode='[0-9]+'", b"versionCode='999'", raw, count=1)
sys.stdout.buffer.write(raw)
PY
chmod 700 "$work/aapt2"
reject 降级
rm "$work/aapt2"
keytool -genkeypair -keystore "$work/mock.jks" -keyalg RSA -alias fixture \
    -storepass transient -dname CN=Fixture -validity 1 2>"$work/keytool.log"
apksigner sign --ks "$work/mock.jks" --ks-pass pass:transient --out "$work/glass" "$previous"
reject 已装应用证书
printf damage >> docs/SMOKE_TEST.md
reject 摘要
echo 'MAC ZIP HOST REHEARSAL PASSED'
