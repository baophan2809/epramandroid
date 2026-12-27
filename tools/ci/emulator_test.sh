#!/usr/bin/env bash
# Runs on the CI emulator. Three stages:
#   1. instrumented UI test at tablet size
#   2. screenshots at phone size
#   3. a real "fill until the system kills the app" run, then check that the next
#      launch recorded it
# Everything worth looking at ends up in ci-out/.
set -uo pipefail

PKG=com.baophan.epram
OUT=ci-out
mkdir -p "$OUT"
fail=0

adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS || true

{
    echo "android $(adb shell getprop ro.build.version.release) api $(adb shell getprop ro.build.version.sdk)"
    adb shell wm size
    adb shell wm density
    adb shell cat /proc/meminfo | head -20
} | tr -d '\r' > "$OUT/device.txt"

run_instrumentation() {
    local label=$1
    shift
    adb shell am instrument -w -r "$@" "$PKG.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r' | tee "$OUT/instrument_$label.txt"
    grep -q "^OK (" "$OUT/instrument_$label.txt"
}

pull_shots() {
    local f
    for f in $(timeout 30 adb shell run-as "$PKG" ls files/shots 2>/dev/null | tr -d '\r'); do
        timeout 30 adb exec-out run-as "$PKG" cat "files/shots/$f" > "$OUT/$f"
    done
}

echo "::group::UI test (tablet size)"
adb logcat -c
if ! run_instrumentation tablet -e class "$PKG.SmokeTest#fillHoldRelease"; then
    echo "::error::UI test failed"
    fail=1
fi
timeout 60 adb logcat -d > "$OUT/logcat_ui_test.txt"
echo "::endgroup::"

echo "::group::Screenshots (phone size)"
adb shell wm size 1080x2340
adb shell wm density 420
sleep 3
if ! run_instrumentation phone -e class "$PKG.SmokeTest#screenshotOnly" -e shotPrefix phone_; then
    echo "::error::phone screenshot pass failed"
    fail=1
fi
adb shell wm size reset
adb shell wm density reset
sleep 3
pull_shots
echo "::endgroup::"

# KILL_SPEED picks the speed mode for this stage: 0 = auto (default), 1 = full speed.
KILL_SPEED=${KILL_SPEED:-0}
echo "::group::Fill until killed (speed mode $KILL_SPEED)"
adb shell am force-stop "$PKG"
adb logcat -c
adb shell am start -n "$PKG/.MainActivity" --ez debug_fill_until_killed true --ei debug_speed "$KILL_SPEED"
first_pid=""
for _ in $(seq 1 60); do
    first_pid=$(timeout 10 adb shell pidof "$PKG" | tr -d '\r')
    [ -n "$first_pid" ] && break
    sleep 0.5
done
if [ -z "$first_pid" ]; then
    echo "::error::app process never appeared"
    fail=1
fi
start=$(date +%s)
killed=0
for _ in $(seq 1 420); do
    pid=$(timeout 10 adb shell pidof "$PKG" | tr -d '\r')
    mem=$(timeout 10 adb shell "grep -E 'MemAvailable|SwapFree' /proc/meminfo" | tr -d '\r' | tr -s ' ' | tr '\n' ' ')
    echo "t=$(($(date +%s) - start))s pid=${pid:-none} $mem" | tee -a "$OUT/kill_timeline.txt"
    # Gone, or already replaced by a fresh process: either way the original one was killed.
    if [ "$pid" != "$first_pid" ]; then
        killed=1
        break
    fi
    sleep 1
done
if [ "$killed" != 1 ]; then
    echo "::error::app was still alive when the wait ran out"
    fail=1
fi
sleep 5
timeout 30 adb shell am start -n "$PKG/.MainActivity"
sleep 10
timeout 30 adb exec-out screencap -p > "$OUT/10_after_kill.png"
timeout 30 adb exec-out run-as "$PKG" cat files/state/history.tsv > "$OUT/history.tsv"
timeout 30 adb exec-out run-as "$PKG" cat files/state/session.log > "$OUT/session.log"
timeout 30 adb shell dumpsys activity exit-info "$PKG" | tr -d '\r' > "$OUT/exit_info.txt"
timeout 60 adb logcat -d > "$OUT/logcat_kill.txt"
echo "--- history.tsv"
cat "$OUT/history.tsv"
if awk -F'\t' '$8 == 1 { found = 1 } END { exit !found }' "$OUT/history.tsv"; then
    echo "kill was recorded"
else
    echo "::error::no killed run in the history after the fill-until-killed stage"
    fail=1
fi
echo "::endgroup::"

exit $fail
