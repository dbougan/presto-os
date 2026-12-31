#!/usr/bin/env bash
# Point a DEVELOPMENT phone at a test server on this PC, through the USB cable:
#   scripts/dev-server.sh SERIAL [PORT]
# Run again after every restart or replug of the phone. To have the phone ask
# for approval again (another server at the same address): NEW=1 scripts/…
set -euo pipefail
S=${1:?serial number}; P=${2:-8443}
adb() { "$(dirname "$0")/../../../out/host/linux-x86/bin/adb" -s "$S" "$@"; }
adb root >/dev/null; sleep 1; adb wait-for-device
[[ $(adb shell getprop ro.build.type | tr -d '\r') == userdebug ]] || { echo "STOP: not a development build" >&2; exit 1; }
adb reverse "tcp:$P" "tcp:$P" >/dev/null
D=/data/data/org.presto.system/files; want="{\"server\":\"https://127.0.0.1:$P\"}"
if [[ ${NEW:-} || $(adb shell cat $D/server.json 2>/dev/null | tr -d '\r') != "$want" ]]; then
  adb shell "rm -f $D/identity.crt $D/request.json; echo '$want' > $D/server.json && chown \$(stat -c %u:%g $D) $D/server.json && chmod 600 $D/server.json && restorecon $D/server.json && kill \$(pidof org.presto.system)"
  echo "server address written; approve the phone on the server"
fi
adb reverse --list
