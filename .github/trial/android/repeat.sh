#!/bin/bash
# repeat.sh <class> <rounds>: runs one device test class again and again on the booted emulator, until the emulator goes away.
set -uo pipefail
app=ai.nuphos.android apks=apps/android/app/build/outputs/apk log="$RUNNER_TEMP/watch/round.txt"
adb install -r -g "$apks/debug/app-debug.apk" && adb install -r -t "$apks/androidTest/debug/app-debug-androidTest.apk" || exit 1
for round in $(seq "$2"); do
  started=$SECONDS
  timeout 180 adb shell am instrument -w -r -e class "$app.$1" "$app.test/androidx.test.runner.AndroidJUnitRunner" > "$log" 2>&1
  if ! timeout 20 adb shell true; then
    echo "Round $round: the emulator went away after $((SECONDS - started)) s, in $(grep 'STATUS: test=' "$log" | tail -1)"
    exit 1
  fi
  grep -qE '^OK \([0-9]+ tests\)' "$log" || { echo "Round $round failed"; grep -vE 'STATUS(_CODE)?:' "$log" | tail -30; exit 1; }
  echo "Round $round: $(grep '^OK' "$log") in $((SECONDS - started)) s"
done
