#!/bin/bash
# Runs the capture and input tests on a connected device and puts its settings back.
#   ADB="adb -s ..." run.sh [lock]     "lock" adds the lock screen test and leaves the device locked
#   CODECS= run.sh lock                only the lock screen test
set -u
A=(${ADB:-adb})
P=io.github.juuns935.cokacremote.h0
S=$P/cokacremote.h0.InputService
sh() { "${A[@]}" shell "$@" </dev/null | tr -d '\r'; }
act() { sh am start -W -n $P/cokacremote.h0.TestActivity "$@" | grep -i 'error\|exception'; }
tell() { sh am broadcast -a cokacremote.h0.RUN -p $P "$@" >/dev/null; }
# Only this app's process and only its own lines: a system log can hold typed keys.
log() {
    lines=$(mktemp)
    # Read as it comes: a busy device throws old lines away within a minute.
    "${A[@]}" logcat --pid="$(sh pidof -s $P)" -v time -s H0:I </dev/null >"$lines" &
    reader=$!
}
settings() {
    echo "appop: $(sh cmd appops get $P PROJECT_MEDIA | tr '\n' ' ')"
    echo "services: $(sh settings get secure enabled_accessibility_services)"
    echo "accessibility_enabled: $(sh settings get secure accessibility_enabled)"
}
put() { if [ "$2" = null ]; then sh settings delete secure "$1" >/dev/null; else sh settings put secure "$1" "'$2'"; fi; }

echo "== before"; settings
services=$(sh settings get secure enabled_accessibility_services)
enabled=$(sh settings get secure accessibility_enabled)
restore() {
    kill "$reader"; wait "$reader" 2>/dev/null
    tr -d '\r' <"$lines" | sed -n 's/^[0-9-]* \([0-9:.]*\) I\/H0[^:]*: /\1 /p'
    rm -f "$lines"
    act --es do stop
    act --es do finish
    put enabled_accessibility_services "$services"
    put accessibility_enabled "$enabled"
    sh cmd appops set $P PROJECT_MEDIA default
    echo "== after"; settings
}
trap restore EXIT

sh cmd appops set $P PROJECT_MEDIA allow
act --es do none; log
echo "== capture"
for codec in ${CODECS-avc hevc}; do
    act --es do stop; sleep 1
    act --es do capture --es codec $codec; sleep 11
done
echo "== input"
if [ "$services" = null ] || [ -z "$services" ]; then list=$S; else list=$services:$S; fi
sh settings put secure enabled_accessibility_services "$list"
sh settings put secure accessibility_enabled 1
act --es do none; sleep 3
[ -z "${CODECS-x}" ] || { tell --es do tap; sleep 1; tell --es do stroke; sleep 3; }
for ms in ${CODECS-16 33 50}; do tell --es do live --ei ms $ms; sleep 7; done
if [ "${1:-}" = pin ]; then
    # Only on a device that is locked already.
    tell --es do wake; sleep 2
    act --ez locked true --es do bouncer; sleep 3
    tell --es do pin; sleep 5
elif [ "${1:-}" = lock ]; then
    echo "== lock"
    act --es do stop; sleep 1
    act --es do capture --ez locked true; sleep 7
    tell --es do lock; sleep 12
    tell --es do wake; sleep 7
    act --ez locked true; sleep 6
    act --ez locked true --es do bouncer; sleep 3
    tell --es do pin; sleep 6
fi
