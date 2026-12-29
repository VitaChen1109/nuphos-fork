#!/bin/bash
# Runs on the booted emulator: installs the app, signs it in to the backend on this runner and walks through the flow.
set -euo pipefail
app=ai.nuphos.android out="$RUNNER_TEMP/live" stack="$RUNNER_TEMP/stack"
apks=apps/android/app/build/outputs/apk
mkdir -p "$out"
port=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["port"])' "$stack/people-mention.json")
# The app is built for one fixed port, which leads to whichever port the backend took.
adb reverse "tcp:$DEVICE_API_PORT" "tcp:$port"
adb install -r -g "$apks/debug/app-debug.apk"
adb install -r -t "$apks/androidTest/debug/app-debug-androidTest.apk"
# By stdin, so the sign-in is on no command line.
adb shell "run-as $app sh -c 'mkdir -p files && cat > files/people-mention.json'" < "$stack/people-mention.json"
status=0
run() { # <phase> <test>
  local log="$out/$1-$2.log" started=$SECONDS
  adb logcat -c
  adb shell am instrument -w -e class "$app.PeopleMentionLiveDeviceTest#$2" -e phase "$1" "$app.test/androidx.test.runner.AndroidJUnitRunner" > "$log" 2>&1 || true
  adb logcat -d -v brief -s PeopleMentionLive:I | grep PeopleMentionLive | tee "$out/$1-$2-notes.txt" || true
  if grep -q '^OK (1 test)' "$log"; then echo "PASS $1 $2 ($((SECONDS - started)) s)"
  else echo "FAIL $1 $2 ($((SECONDS - started)) s)"; head -30 "$log"; status=1; fi
}
adb shell cmd uimode night no; run light menu
adb shell cmd uimode night yes; run dark menu
adb shell cmd uimode night no
run light deleted
run light picked
adb pull "/sdcard/Android/data/$app/files/people-mention/." "$out/" || status=1
ls -l "$out"
exit $status
