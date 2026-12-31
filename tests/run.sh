#!/usr/bin/env bash
# The tests that need no phone. Run in the build container.
set -euo pipefail
cd "$(dirname "$0")/.."
J=../../prebuilts/jdk/jdk21/linux-x86/bin; [[ -x $J/javac ]] || { echo "no JDK at $J" >&2; exit 1; }
T=$(mktemp -d); trap 'rm -r "$T"' EXIT
"$J/javac" -d "$T" apps/System/src/org/presto/system/ServerUrl.java tests/host/*.java
"$J/java" -cp "$T" org.presto.system.ServerUrlTest
