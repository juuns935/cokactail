#!/usr/bin/env bash
# Runs the C tests of a build with TAILRTC_BUILD_TESTS=ON on the connected device.
set -euo pipefail

to=/data/local/tmp/cokacremote-tests
adb shell "rm -rf $to; mkdir $to"
failed=0
while read -r test; do
    name="$(basename "$test")"
    adb push "$test" "$to/" >/dev/null
    if adb shell "$to/$name" </dev/null; then echo "PASS $name"; else echo "FAIL $name"; failed=1; fi
done < <(find "$1" -type f -name 'test_*' ! -name '*.*' -perm -u+x | sort)
adb shell "ls $to | wc -l; rm -rf $to"
exit "$failed"
