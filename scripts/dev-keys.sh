#!/usr/bin/env bash
# The certificates of this PC's test servers, once, and their root into the
# development build. Every developer has their own; none are in git.
#   scripts/dev-keys.sh     then build: scripts/build.sh
# Existing certificates are kept and only put into place again.
set -euo pipefail
umask 077
here=$(cd "$(dirname "$0")/.." && pwd)
top=$(cd "$here/../../.." && pwd)
D=${D:-$top/presto-dev}; P=$top/presto-shared/out/presto-pki
if [[ ! -s $D/pki/root.crt ]]; then
    [[ -x $P ]] || { echo "STOP: $P is missing (presto-shared, README.md)" >&2; exit 1; }
    "$P" init-root -out "$D/pki" -cn "Presto DEV Root CA (test servers, not production)"
    "$P" enroll-ca -root "$D/pki" -out "$D/pki"
    "$P" server-cert -root "$D/pki" -out "$D/pki" -ip 127.0.0.1 -dns presto.test
fi
install -D -m 644 "$D/pki/root.crt" "${ASSETS:-$here/apps/System/app/assets}/dev-root.crt"
echo "The development build trusts the test servers of $D."
