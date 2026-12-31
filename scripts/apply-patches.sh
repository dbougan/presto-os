#!/usr/bin/env bash
# Apply Presto's patches to the GrapheneOS tree (as local commits).
# Re-run after every `repo sync` / gos-sync to a new tag. Idempotent.
set -euo pipefail
top=$(cd "$(dirname "$0")/../../.." && pwd)
pdir=$top/vendor/presto-os/patches
cd "$pdir"
find . -name '*.patch' | sort | while read -r p; do
    proj=$(dirname "${p#./}")
    if git -C "$top/$proj" apply --reverse --check "$pdir/$p" 2>/dev/null; then
        echo "already applied: $proj  ${p##*/}"
    else
        echo "applying:        $proj  ${p##*/}"
        git -C "$top/$proj" am -3 -q "$pdir/$p"
    fi
done
