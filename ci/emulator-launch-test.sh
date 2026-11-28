#!/usr/bin/env bash
# Emulator launch test for YT-DL Test: installs the APK, launches
# MainActivity, verifies it stays on top with the process alive, checks
# the UI dump carries the app's own labels, screenshots both screens,
# and fails on any FATAL EXCEPTION for the app.
set -u
cd "$(dirname "$0")/.."
APK=app/build/outputs/apk/debug/app-debug.apk
PKG=dev.moriya.ytdltest
FAIL=0
note_fail() { echo "LAUNCH-TEST FAILURE: $1"; FAIL=1; }
top_activity() { adb shell dumpsys activity activities 2>/dev/null | grep "topResumedActivity" | head -1; }
wait_until() {
  local timeout=$1 desc=$2; shift 2
  local waited=0
  while [ $waited -lt $timeout ]; do
    if "$@" >/dev/null 2>&1; then echo "wait ok: $desc (${waited}s)"; return 0; fi
    sleep 2; waited=$((waited + 2))
  done
  echo "wait timeout: $desc (${timeout}s)"; return 1
}
top_is() { top_activity | grep -q "$PKG/.$1"; }
pid_alive() { [ -n "$(adb shell pidof $PKG 2>/dev/null | tr -d '\r\n')" ]; }

dismiss_anr() {
  # A system "isn't responding" dialog (the launcher ANR-ing under
  # emulator load) would otherwise sit on top of every screenshot and
  # hijack the UI dump. Tap its "Wait". (Same guard as yt-client's
  # launch test; the 2026-11-28 first run failed exactly this way --
  # the app behind the dialog was fully working, feed included.)
  adb shell uiautomator dump /sdcard/anr_dump.xml >/dev/null 2>&1 || return 0
  adb pull /sdcard/anr_dump.xml anr_dump.xml >/dev/null 2>&1 || return 0
  grep -q "isn't responding" anr_dump.xml || return 0
  local node bounds nums
  node=$(grep -o 'text="Wait"[^>]*' anr_dump.xml | head -1)
  bounds=$(echo "$node" | grep -o 'bounds="\[[0-9,]*\]\[[0-9,]*\]"' | head -1)
  nums=$(echo "$bounds" | grep -o '[0-9]\+')
  set -- $nums
  if [ $# -eq 4 ]; then
    local cx=$(( ($1 + $3) / 2 )) cy=$(( ($2 + $4) / 2 ))
    echo "ANR dialog detected; tapping 'Wait' at $cx,$cy"
    adb shell input tap "$cx" "$cy" || true
    sleep 2
  fi
}

adb root || true
wait_until 15 "adb responsive" adb shell echo ok || true
adb install -r "$APK" || note_fail "adb install failed"
# v0.1.8 asks for POST_NOTIFICATIONS on first launch; pre-grant it so
# the grant dialog does not sit on top of MainActivity and fail the
# on-top check (the app behind the dialog was working fine).
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb logcat -c || true

adb shell am start -n $PKG/.MainActivity
wait_until 60 "MainActivity on top" top_is MainActivity || true
top=$(top_activity); echo "top after MainActivity launch: $top"
echo "$top" | grep -q "$PKG/.MainActivity" || note_fail "MainActivity not top"
wait_until 15 "process alive" pid_alive || note_fail "process dead after MainActivity"
# Let the economy feed fetch run; success or a surfaced error both count
# as the screen working -- what must not happen is a crash or a blank UI.
sleep 10
dismiss_anr
adb exec-out screencap -p > screenshot-main.png 2>/dev/null
echo "screenshot: screenshot-main.png ($(stat -c%s screenshot-main.png 2>/dev/null) bytes)"
adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1 || true
adb pull /sdcard/window_dump.xml window_dump.xml >/dev/null 2>&1 || true
if grep -qE "YT-DL Test|最大並列|連続選択" window_dump.xml 2>/dev/null; then
  echo "OK: main screen labels found in UI dump"
else
  note_fail "main screen labels not found in UI dump"
fi

adb shell am start -n $PKG/.DetailActivity --es video_id dQw4w9WgXcQ --es title "launch_test"
wait_until 45 "DetailActivity on top" top_is DetailActivity || true
top=$(top_activity); echo "top after DetailActivity launch: $top"
echo "$top" | grep -q "$PKG/.DetailActivity" || note_fail "DetailActivity not top"
sleep 3
dismiss_anr
adb exec-out screencap -p > screenshot-detail.png 2>/dev/null
echo "screenshot: screenshot-detail.png ($(stat -c%s screenshot-detail.png 2>/dev/null) bytes)"

wait_until 10 "process alive at end" pid_alive || note_fail "process dead at end"
adb logcat -d -v threadtime > logcat.txt 2>&1 || true
if grep -q "FATAL EXCEPTION" logcat.txt && grep -A3 "FATAL EXCEPTION" logcat.txt | grep -q "$PKG"; then
  note_fail "FATAL EXCEPTION for $PKG in logcat"
fi
echo "LAUNCH_TEST_FAIL=$FAIL"
exit $FAIL
