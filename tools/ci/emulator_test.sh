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

# INSTALL_ABI forces the app onto one of the ABIs in the universal APK, e.g. armeabi-v7a
# on an x86 image that can translate ARM code. Empty means the device's own choice.
INSTALL_ABI=${INSTALL_ABI:-}
echo "device ABIs: $(adb shell getprop ro.product.cpu.abilist | tr -d '\r')"
if [ -n "$INSTALL_ABI" ]; then
    adb install -r --abi "$INSTALL_ABI" app/build/outputs/apk/debug/app-debug.apk || { echo "::error::install with ABI $INSTALL_ABI failed"; exit 1; }
else
    adb install -r app/build/outputs/apk/debug/app-debug.apk || { echo "::error::install failed"; exit 1; }
fi
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || { echo "::error::test APK install failed"; exit 1; }
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

{
    echo "android $(adb shell getprop ro.build.version.release) api $(adb shell getprop ro.build.version.sdk)"
    echo "device ABIs: $(adb shell getprop ro.product.cpu.abilist)"
    adb shell dumpsys package "$PKG" | grep -E 'primaryCpuAbi|versionName|minSdk'
    adb shell wm size
    adb shell wm density
    adb shell cat /proc/meminfo | head -20
} | tr -d '\r' > "$OUT/device.txt"
cat "$OUT/device.txt"

# pidof does not exist on the oldest images, and plain ps only lists everything before Android 8.
app_pid() {
    local out
    out=$(timeout 10 adb shell pidof "$PKG" 2>/dev/null | tr -d '\r')
    case "$out" in
        '' | *[!0-9\ ]*)
            out=$(timeout 10 adb shell ps -A 2>/dev/null | tr -d '\r' | awk -v p="$PKG" '$NF == p { print $2; exit }')
            if [ -z "$out" ]; then
                out=$(timeout 10 adb shell ps 2>/dev/null | tr -d '\r' | awk -v p="$PKG" '$NF == p { print $2; exit }')
            fi
            ;;
    esac
    echo "$out" | awk '{ print $1 }'
}

mem_line() {
    timeout 10 adb shell cat /proc/meminfo | tr -d '\r' | grep -E '^(MemFree|MemAvailable|SwapFree):' | tr -s ' ' | tr '\n' ' '
}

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
# 720x1520 at 320 dpi is 360 dp wide: the narrowest common phone layout.
adb shell wm size 720x1520
adb shell wm density 320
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
    first_pid=$(app_pid)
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
    pid=$(app_pid)
    echo "t=$(($(date +%s) - start))s pid=${pid:-none} $(mem_line)" | tee -a "$OUT/kill_timeline.txt"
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
