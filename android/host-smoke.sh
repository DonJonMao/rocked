#!/usr/bin/env bash
# No devices or field credentials. Force every unit-test task to produce fresh XML.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
unset ROCKED_LIVE_TEST DEVICE_TOKEN
if [[ -z "${JAVA_HOME:-}" && -x "/opt/homebrew/opt/openjdk@17/bin/java" ]]; then
  export JAVA_HOME="/opt/homebrew/opt/openjdk@17"
fi
if [[ -n "${JAVA_HOME:-}" ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
echo "== shell syntax =="
for script in ./*.sh; do bash -n "$script"; done
if grep -ER 'Manifest\.permission\.BLUETOOTH_ADVERTISE' phone-app/src/main/java >/dev/null; then
  echo "手机端不得主动申请蓝牙广播权限" >&2
  exit 1
fi
grep -FRq 'abortBroadcast()' glass-app/src/main/java

gradle_args=(--console=plain)
while [[ $# -gt 0 ]]; do
  case "$1" in
    --offline|--no-daemon|--max-workers=*) gradle_args+=("$1"); shift ;;
    -I|--init-script) gradle_args+=("$1" "$2"); shift 2 ;;
    *) echo "主机回归只接受离线、Gradle 进程或仓库初始化选项" >&2; exit 2 ;;
  esac
done
for module in protocol phone-app glass-app; do
  for variant in Debug Release; do
    gradle_args+=(":${module}:test${variant}UnitTest" --rerun ":${module}:lint${variant}" ":${module}:assemble${variant}")
  done
done
echo "== Gradle tests, lint and APKs =="
started="$(python3 -c 'import time; print(time.time_ns())')"
./gradlew "${gradle_args[@]}"

echo "== JUnit XML =="
python3 - "$started" <<'PY'
from pathlib import Path
import sys, xml.etree.ElementTree as ET
for module in ("protocol", "phone-app", "glass-app"):
    for variant in ("Debug", "Release"):
        source = Path(module) / "build/test-results" / f"test{variant}UnitTest"
        totals = dict.fromkeys(["tests", "skipped", "errors", "failures"], 0)
        for report in source.glob("TEST-*.xml"):
            if report.stat().st_mtime_ns < int(sys.argv[1]):
                sys.exit(f"{module} {variant} 发现过期 XML")
            suite = ET.parse(report).getroot()
            for key in totals:
                totals[key] += int(suite.attrib.get(key, 0))
        print(module, variant, totals)
        if totals["tests"] <= totals["skipped"] or totals["failures"] or totals["errors"]:
            sys.exit(f"{module} {variant} 缺少成功执行的测试，或存在失败")
PY
echo "== Single-task evidence archive and simulated USB retrieval =="
python3 export-smoke.py -v
python3 -B bundle-smoke.py -v
python3 -B catalog-smoke.py -v
echo "== Release inspection. Unsigned builds cannot be installed or copied. =="
./release-check.sh --allow-unsigned
echo "== Offline routing and signature checks =="
./field-script-smoke.sh
echo "== Private signed Debug bundle =="
output="$(./sync-candidate.sh)"
echo "$output"
directory="$(printf '%s\n' "$output" | tail -1)"
"$directory/install-mac.sh"
if command -v sha256sum >/dev/null; then
  (cd "$directory" && sha256sum -c SHA256SUMS)
else
  (cd "$directory" && shasum -a 256 -c SHA256SUMS)
fi
echo "HOST SMOKE PASSED"
