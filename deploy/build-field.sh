#!/usr/bin/env bash
# Explicit private Debug build only. No server access, installation or deployment.
set -euo pipefail
umask 077
unset ROCKED_LIVE_TEST DEVICE_TOKEN
cd "$(dirname "$0")/.."

usage() {
    echo "用法: deploy/build-field.sh --field-config inspection.properties [--commissioning-ca] [--offline] [--phone-package ID] [--glass-package ID]" >&2
    exit 2
}

configured=false
extra=(-PfieldConfig=inspection.properties)
phone=com.inspection.demo.phone
glass=com.inspection.demo.glass
while [[ $# -gt 0 ]]; do
    case "$1" in
        --field-config) [[ "${2:-}" == inspection.properties ]] || usage; configured=true; shift 2 ;;
        --commissioning-ca) extra+=(-PcommissioningCa=true); shift ;;
        --offline) extra+=(--offline); shift ;;
        --phone-package) [[ -n "${2:-}" ]] || usage; phone="$2"; shift 2 ;;
        --glass-package) [[ -n "${2:-}" ]] || usage; glass="$2"; shift 2 ;;
        *) usage ;;
    esac
done
[[ "$configured" == true ]] || usage
python3 deploy/configure-phone.py --check

build_root="${ANDROID_BUILD_ROOT:-${XDG_CACHE_HOME:-$HOME/.cache}/rocked-android}"
export JAVA_HOME="${JAVA_HOME:-$build_root/jdk}"
export ANDROID_HOME="${ANDROID_HOME:-$build_root/sdk}"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$build_root/gradle-cache}"
export PATH="$JAVA_HOME/bin:$build_root/tools:$PATH"
gradle="$build_root/gradle-8.6/bin/gradle"
if [[ ! -x "$gradle" ]]; then gradle="$PWD/android/gradlew"; fi
if [[ "$(uname -m)" == aarch64 && -x "$build_root/tools/aapt2" ]]; then
    extra+=("-Pandroid.aapt2FromMavenOverride=$build_root/tools/aapt2")
fi
"$gradle" -p android :phone-app:assembleDebug :glass-app:assembleDebug \
    :phone-app:testDebugUnitTest --rerun :glass-app:testDebugUnitTest --rerun :protocol:testDebugUnitTest --rerun \
    :phone-app:lintDebug :glass-app:lintDebug :protocol:lintDebug --console=plain --max-workers=4 "${extra[@]}"

output="$(android/sync-candidate.sh --phone-package "$phone" --glass-package "$glass")"
printf '%s\n' "$output"
python3 - "${output##*$'\n'}" <<'PY'
from pathlib import Path
import sys
import zipfile

root = Path(sys.argv[1]).resolve()
if root.parent != Path("android/.private").resolve() or not root.name.startswith("debug-"):
    sys.exit("私有打包路径无效")
bundle = root.with_suffix(".zip")
files = ["README.md", "build.json", "SHA256SUMS", "install-mac.sh",
         "apk/glass-app-debug.apk", "apk/phone-app-debug.apk"]
files.extend("docs/" + name for name in [
    "field.py", "device-preflight.sh", "field-install.sh", "field-commission.sh",
    "field-diagnostics.sh", "release-check.sh", "FIELD_HANDOFF.md", "SMOKE_TEST.md", "glass-export.py",
])
paths = [root / name for name in files]
if any(not path.is_file() or path.resolve() != path for path in paths):
    sys.exit("私有交付文件缺少或路径异常")
with zipfile.ZipFile(bundle, "x", zipfile.ZIP_DEFLATED) as archive:
    for path in paths:
        archive.write(path, path.relative_to(root.parent))
print("私有 Debug 联调包", bundle)
PY
