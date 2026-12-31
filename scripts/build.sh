#!/usr/bin/env bash
# Build the phone image, and with "ota" also the update package for the
# control server. Run in the android-build container.
#   scripts/build.sh 2026121511 [ota]
# Number and date are always set together: the phone only takes a system
# update with a newer date, and the date is only rebuilt with a new number.
set -eo pipefail
num=${1:?build number, e.g. $(date +%Y%m%d)01}
cd "$(dirname "$0")/../../.."
[[ -e vendor/presto-os/apps/System/app/assets/dev-root.crt ]] || { echo "STOP: no root certificate of a test server in the app: run scripts/dev-keys.sh (or is a production build running?)" >&2; exit 1; }
export BUILD_NUMBER=$num BUILD_DATETIME=$(date +%s)
source build/envsetup.sh >/dev/null
lunch "caiman-cur-${VARIANT:-userdebug}" >/dev/null
if [[ ${2:-} != ota ]]; then
    m
    exit
fi
m droid otapackage
mkdir -p releases
zip=releases/presto-system-$num.zip
cp -L out/soong/.intermediates/build/soong/fsgen/caiman_generated_device/android_arm64_armv9-a_cortex-a76/ota.zip "$zip"
unzip -p "$zip" META-INF/com/android/metadata | grep -E '^post-(build-incremental|timestamp)='
ls -l "$zip"
