#!/bin/bash
# repeat.sh <class> <rounds> <record>: runs one device test class again and again on the booted emulator, until the emulator goes
# away. Each round adds a line to the record: ok, gone (the emulator went away) or failed (a test failed).
set -uo pipefail
app=ai.nuphos.android log="$RUNNER_TEMP/round.txt"
adb install -r -g "$APKS/debug/app-debug.apk" && adb install -r -t "$APKS/androidTest/debug/app-debug-androidTest.apk" || exit 1
for round in $(seq "$2"); do
  started=$SECONDS word=ok
  timeout 240 adb shell am instrument -w -r -e class "$app.$1" "$app.test/androidx.test.runner.AndroidJUnitRunner" > "$log" 2>&1
  if ! timeout 20 adb shell true; then word=gone
  elif ! grep -qE '^OK \([1-9][0-9]* tests\)' "$log"; then word=failed; grep -vE 'STATUS(_CODE)?:' "$log" | tail -30; fi
  printf '%s\t%s\t%s\t%s\n' "$round" "$word" "$((SECONDS - started))" "$(grep 'STATUS: test=' "$log" | tail -1 | cut -d= -f2 | tr -d '\r')" | tee -a "$3"
  [ "$word" = ok ] || exit 1
done
