#!/usr/bin/env bash
# Simulated devices only. The APK, signature, resources and digest are real.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
work="$(mktemp -d "${TMPDIR:-/tmp}/glass3-smoke.XXXXXXXX")"
trap 'rm -rf "$work"' EXIT
export SMOKE_ROOT="$work"
cp mock-adb.py "$work/adb"
chmod +x "$work/adb"
export PATH="$work:$PATH"
: > "$work/invocations"
g=(--glass fixture-101 --adb "$work/adb")
dual=("${g[@]}" --phone fixture-202)
expect_stop() {
    local reason="$1"; shift
    : > "$work/invocations"
    if "$@" >"$work/reject" 2>&1; then echo "未阻断 $reason" >&2; exit 1; fi
    if ! grep -Fq "$reason" "$work/reject"; then cat "$work/reject"; exit 1; fi
    if grep -q ' install ' "$work/invocations"; then echo '校验失败后仍执行安装' >&2; exit 1; fi
    echo "阻断已验证 $reason"
}
echo '模拟 adb，未接触真机'
./field-install.sh "${g[@]}" >"$work/check"
if grep -q ' install ' "$work/invocations"; then echo '默认不得安装' >&2; exit 1; fi
expect_stop '指定' ./field-install.sh --install
expect_stop '指定' ./field-install.sh --reuse-installed
expect_stop '找不到' ./field-install.sh --reuse-installed "${g[@]}"
expect_stop '授权' ./field-install.sh --install --glass denied --adb "$work/adb"
expect_stop '角色' ./field-install.sh --install --glass fixture-202 --adb "$work/adb"
SCENARIO=full expect_stop '空间' ./field-install.sh --install "${g[@]}"
SCENARIO=full expect_stop '空间' ./field-install.sh --install --reuse-installed "${g[@]}"
SCENARIO=old expect_stop 'API' ./field-install.sh --install "${g[@]}"
expect_stop '证书' ./field-install.sh "${g[@]}" --install --cert-sha256 "$(printf '%064d' 1)"
expect_stop '包名' ./field-install.sh "${g[@]}" --install --glass-package invalid.pkg
expect_stop 'Release' ./field-install.sh "${g[@]}" --variant release --install
expect_stop 'AK/SK' ./field-install.sh --install "${dual[@]}"
expect_stop '私有' ./sync-candidate.sh --out ../artifacts/public
./field-install.sh --install --reuse-installed "${g[@]}" > "$work/installed"
grep -Fq 'glass install -r' "$work/invocations"
: > "$work/invocations"
SCENARIO=full ./field-install.sh --install --reuse-installed "${g[@]}" > "$work/reused"
grep -Fq '跳过安装' "$work/reused"
./field-install.sh --reuse-installed "${g[@]}" > "$work/matched"
if grep -q ' install ' "$work/invocations"; then echo '重连重复安装'; exit 1; fi
echo "重连复用完全一致的 APK，未执行重装"
./field-install.sh "${g[@]}" > "$work/upgrade"
grep -Fq '同签名' "$work/upgrade"
./field-diagnostics.sh "${g[@]}" --out "simulated-diag-${work##*.}" >"$work/diagnostics-path"
diag="$(tail -1 "$work/diagnostics-path")"
[[ -s "$diag/artifacts.json" ]]
grep -q 'glass-app-debug.apk' "$diag/artifacts.json"
if grep -ERq 'SECRET_TOKEN|SSID|fixture-|99:99:' "$diag"; then echo '诊断泄露' >&2; exit 1; fi
# A valid package with a different signer must never replace the original.
keytool -genkeypair -keystore "$work/alternate.jks" -keyalg RSA -alias fixture \
  -storepass transient -dname CN=Fixture -validity 1 2>"$work/keytool.log"
if ! command -v apksigner >/dev/null; then
  signer="$(python3 -c 'import field; print(field.tool("apksigner"))')"
else
  signer="$(command -v apksigner)"
fi
mv "$work/glass" "$work/original.apk"
"$signer" sign --ks "$work/alternate.jks" --ks-pass pass:transient --out "$work/glass" "$work/original.apk"
expect_stop '已装应用证书' ./field-install.sh --install "${g[@]}"
mv "$work/original.apk" "$work/glass"
# Sign only a disposable copy of the unsigned Release with the throwaway
# fixture key to check selection with both variants present. No test key or
# signed test build leaves the temporary directory.
unsigned="glass-app/build/outputs/apk/release/glass-app-release-unsigned.apk"
if [[ -s "$unsigned" ]]; then
    echo '临时测试证书，仅验证 Release 选择和签名阻断'
    demo="$work/sandbox/android"
    release="$demo/glass-app/build/outputs/apk/release"
    mkdir -p "$release" "$work/sandbox/seed"
    cp ../seed/building4-catalog.json "$work/sandbox/seed/"
    cp ./*.sh field.py glass-export.py FIELD_HANDOFF.md SMOKE_TEST.md "$demo/"
    cp -R glass-app/build/outputs/apk/debug "$release/../"
    "$signer" sign --ks "$work/alternate.jks" --ks-pass pass:transient \
        --out "$release/glass-app-release.apk" "$unsigned"
    echo '{"variantName":"release","elements":[{"outputFile":"glass-app-release.apk"}]}' > "$release/output-metadata.json"
    pin="$(keytool -exportcert -keystore "$work/alternate.jks" -alias fixture -storepass transient | \
        python3 -c 'import sys,hashlib; print(hashlib.sha256(sys.stdin.buffer.read()).hexdigest())')"
    expect_stop '证书' "$demo/release-check.sh" --glass-only --require-signed --cert-sha256 "$(printf '%064d' 1)"
    "$demo/package-release.sh" --skip-build --glass-only --cert-sha256 "$pin" --out synthetic > "$work/mock-package"
    bundle="$demo/.private/synthetic"
    expect_stop '已装应用证书' "$bundle/install-mac.sh" --install "${g[@]}"
    mv "$work/glass" "$work/debug.apk"
    SCENARIO=release "$bundle/install-mac.sh" --install "${g[@]}" > "$work/release"
    grep -q 'glass install -r .*glass-app-release.apk' "$work/invocations"
    mv "$work/debug.apk" "$work/glass"
    printf damage >> "$bundle/apk/glass-app-release.apk"
    expect_stop '摘要' "$bundle/install-mac.sh" --install "${g[@]}"
else
    echo '未找到 unsigned Release，临时签名正向演练未执行'
fi
# Positive dual-device simulation only. Exercise the credential-presence branch
# by replacing only aapt2's public capability flag in this test subprocess.
export REAL_AAPT="$(command -v aapt2 || true)"
if [[ -z "$REAL_AAPT" ]]; then
    export REAL_AAPT="$(python3 -c 'import field; print(field.tool("aapt2"))')"
fi
cat >"$work/aapt2" <<'PY'
#!/usr/bin/env python3
import os, re, subprocess, sys
data=subprocess.check_output([os.environ['REAL_AAPT'],*sys.argv[1:]])
if sys.argv[1:3] == ['dump','resources']:
    data=data.replace(b'PAIRING_UNCONFIGURED',b'PAIRING_CONFIGURED')
if sys.argv[1:3] == ['dump','badging'] and os.environ.get('SCENARIO') == 'downgrade' and sys.argv[3].endswith('/base.apk'):
    data=re.sub(rb"versionCode='[0-9]+'", b"versionCode='999'", data, count=1)
sys.stdout.buffer.write(data)
PY
chmod +x "$work/aapt2"
echo '模拟已安装版本较高'
SCENARIO=downgrade expect_stop '降级' ./field-install.sh --install "${g[@]}"
echo '模拟双端 AK/SK 已配置标志，仅验证安装路由'
expect_stop '角色' ./field-install.sh --install --glass fixture-202 --adb "$work/adb" --phone fixture-101
SCENARIO=wrongabi expect_stop 'ABI' ./field-install.sh --install "${dual[@]}"
./field-commission.sh --install --out "simulated-dual-${work##*.}" "${dual[@]}" > "$work/commission"
for role in glass phone; do grep -Fq "$role install -r" "$work/invocations"; done
echo 'FIELD SCRIPT SMOKE PASSED'
