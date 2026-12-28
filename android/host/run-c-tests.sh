#!/usr/bin/env bash
# Runs the C tests of a build with TAILRTC_BUILD_TESTS=ON on the connected device.
set -euo pipefail

to=/data/local/tmp/cokacremote-tests
adb shell "rm -rf $to; mkdir $to"
failed=0
while read -r test; do
    name="$(basename "$test")"
    adb push "$test" "$to/" >/dev/null
    # Some of them measure time, and an emulator can stand still for a moment. What fails each time is broken.
    result=FAIL
    for attempt in 1 2 3; do
        if adb shell "$to/$name" </dev/null; then result=PASS; break; fi
        sleep 10
    done
    echo "$result $name (attempt $attempt)"
    [ "$result" = PASS ] || failed=1
done < <(find "$1" -type f -name 'test_*' ! -name '*.*' -perm -u+x | sort)
adb shell "ls $to | wc -l; rm -rf $to"
exit "$failed"
