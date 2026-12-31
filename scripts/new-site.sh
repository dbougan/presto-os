#!/usr/bin/env bash
# Sets up an installation of its own: certificates, system signing keys, and
# the folder presto-site next to the source tree, a git repo with everything
# public that production builds need (addresses, root certificate). The code
# repos hold none of it, so every installation has its own.
#   scripts/new-site.sh     in your own terminal, with your password manager open
# The first run makes presto-site/site.conf to fill in. Run it again after that:
# finished parts are skipped, and the public files are checked and written again.
# Rehearsal: SITE, PKI and KEYS_TOP are other folders.
set -euo pipefail
umask 022
here=$(cd "$(dirname "$0")/.." && pwd)
aosp=$(cd "$here/../.." && pwd)
top=$(dirname "$aosp")
SITE=${SITE:-$top/presto-site} PKI=${PKI:-$top/pki/presto} KEYS_TOP=${KEYS_TOP:-$aosp/keys}
die() { echo "STOP: $*" >&2; exit 1; }
part() { printf '\n\033[1m=== %s\033[0m\n' "$1"; }

if [[ ! -s $SITE/site.conf ]]; then
    mkdir -p "$SITE"
    cp "$here/site.example.conf" "$SITE/site.conf"
    printf '%s\n' '*.key' '*.pk8' '*.pem' '*.swp' >"$SITE/.gitignore"
    [[ -d $SITE/.git ]] || git -C "$SITE" init -q -b main
    echo "Made $SITE/site.conf. Fill it in, then run this again."
    exit
fi
CONTROLS_ADDRESS= CONTROLS_NAME= TIME_ZONE=
source "$SITE/site.conf"
python3 -I -c 'import ipaddress,sys; ipaddress.IPv4Address(sys.argv[1])' "$CONTROLS_ADDRESS" 2>/dev/null || die "CONTROLS_ADDRESS in $SITE/site.conf isn't an IP address"
[[ $CONTROLS_ADDRESS != 192.0.2.* ]] || die "$SITE/site.conf still has the example address"
python3 -I -c 'import sys,zoneinfo; zoneinfo.ZoneInfo(sys.argv[1])' "$TIME_ZONE" 2>/dev/null || die "TIME_ZONE in $SITE/site.conf isn't a time zone like America/New_York"

part "1 of 3: the server's certificate"
if [[ -s $PKI/controls/server.crt ]]; then echo "Done already."; else
    "$top/presto-shared/scripts/make-certs.sh" "$PKI" "Presto Controls Root CA" "Presto Controls Root CA key" \
        "controls=$CONTROLS_ADDRESS,$CONTROLS_NAME"
fi

part "2 of 3: the system signing keys (phones only start and update to systems signed with these)"
if [[ -s $KEYS_TOP/caiman/avb.pem ]]; then echo "Done already."; else
    [[ -t 0 ]] || die "run this in a terminal"
    [[ ! -e $KEYS_TOP/caiman && ! -e $aosp/keys/caiman ]] || die "unfinished keys in $KEYS_TOP/caiman or $aosp/keys/caiman"
    echo "Let your password manager make the passphrase, in an entry 'Presto signing keys'. Don't leave it empty."
    (umask 077; cd "$aosp" && script/generate-keys caiman) # only works from there
    [[ $KEYS_TOP == "$aosp/keys" ]] || { mkdir -p "$KEYS_TOP"; mv "$aosp/keys/caiman" "$KEYS_TOP/"; }
    grep -q 'ENCRYPTED PRIVATE KEY' "$KEYS_TOP/caiman/avb.pem" ||
        die "the signing keys have no passphrase; delete $KEYS_TOP/caiman and run this again"
    (umask 077; tar -C "$KEYS_TOP" -cf "$PKI/presto-signing-keys.tar" caiman)
    read -rp "Attach $PKI/presto-signing-keys.tar to the same entry. Attached? Press Enter to go on. " _
fi

part "3 of 3: the public files in $SITE"
root=$PKI/controls/root.crt
! grep -q 'PRIVATE KEY' "$root" || die "$root holds a private key"
openssl verify -CAfile "$root" -verify_ip "$CONTROLS_ADDRESS" "$PKI/controls/server.crt" >/dev/null ||
    die "the server's certificate isn't for $CONTROLS_ADDRESS: make a new one, or correct site.conf"
install -D -m 644 "$root" "$SITE/vendor/presto-os/apps/System/app/assets/root.crt"
mkdir -p "$SITE/vendor/presto-os/config"
printf '# Written by scripts/new-site.sh from site.conf.\nPRESTO_SERVER := https://%s\nPRESTO_TIME_ZONE := %s\n' "$CONTROLS_ADDRESS" "$TIME_ZONE" >"$SITE/vendor/presto-os/config/server.mk"
git -C "$SITE" status --short
echo "Done. Commit what changed in $SITE; production builds need it committed."
