#!/bin/bash
# device.sh <out dir> <classes or tests> [listing|-] [name=value]...: runs device tests on the booted emulator, from apps/android.
# With `listing`, it first asks the installed app which tests those are, all.txt, and which this shard has, listing.txt.
set -uo pipefail
out=$1 chosen=$2 list=$3; shift 3
app=ai.nuphos.android runner=ai.nuphos.android.test/androidx.test.runner.AndroidJUnitRunner apks=app/build/outputs/apk
mkdir -p "$out"
emulator -version 2>/dev/null | head -1 || true
if [ "$list" = listing ]; then
  adb install -r "$apks/debug/app-debug.apk" && adb install -r -t "$apks/androidTest/debug/app-debug-androidTest.apk" || exit 1
  shard=(); for pair in "$@"; do case $pair in numShards=* | shardIndex=*) shard+=(-e "${pair%%=*}" "${pair#*=}") ;; esac; done
  # `log` names the tests without running them.
  timeout 300 adb shell am instrument -w -r -e log true -e class "$chosen" "$runner" > "$out/all.txt" || exit 1
  timeout 300 adb shell am instrument -w -r -e log true "${shard[@]}" -e class "$chosen" "$runner" > "$out/listing.txt" || exit 1
  # So that the tests start on an app that never ran, as they do in ci.yml.
  adb uninstall "$app.test"; adb uninstall "$app"
fi
# The whole log of the tests stays on the runner; crashlog.py picks the ends of processes from it. A failed capture gets its own line
# in the status file and its own step in the workflow, and does not change how the tests ended.
here=$(cd "$(dirname "$0")" && pwd) private="$RUNNER_TEMP/device-log"; whole="$private/whole.txt" lost=""
rm -rf "$private"; mkdir -p "$private/picked"
logged() { grep -q "lane-log *: $1" "$whole"; }
timeout 20 adb logcat -G 16M || lost="its buffers cannot be made larger"
adb logcat -b main,system,events,crash -v threadtime > "$whole" 2> "$private/errors.txt" < /dev/null & recorder=$!
trap 'kill "$recorder" 2>/dev/null' EXIT
for _ in $(seq 30); do timeout 20 adb shell log -p i -t lane-log "recorder starts"; sleep 1; logged "recorder starts" && break; done
timeout 20 adb shell log -p i -t lane-log "tests begin"  # Once: crashlog.py takes exactly one.
for _ in $(seq 10); do logged "tests begin" && break; sleep 1; done
properties=("-Pandroid.testInstrumentationRunnerArguments.class=$chosen")
for pair in "$@"; do properties+=("-Pandroid.testInstrumentationRunnerArguments.$pair"); done
./gradlew --no-daemon :app:connectedDebugAndroidTest "${properties[@]}"
status=$?
timeout 20 adb shell log -p i -t lane-log "tests end"
for _ in $(seq 10); do logged "tests end" && break; sleep 1; done
kill -0 "$recorder" 2>/dev/null || lost="${lost:+$lost; }the recorder stopped before the tests ended"
kill "$recorder" 2>/dev/null; wait "$recorder" 2>/dev/null
covers=$(python3 -I "$here/crashlog.py" pick "$whole" "$private/picked/process-ends.txt") || lost="${lost:+$lost; }${covers:-its lines cannot be picked}"
# Before anything of it is printed: the job's log is public as well.
if python3 -I "$here/public.py" "$private/picked"; then
  cat "$private/picked/process-ends.txt"; cp "$private/picked/process-ends.txt" "$out/"
else lost="${lost:+$lost; }what was picked is not fit to be public, and is withheld"; fi
# An emulator that went away by itself, which a failed test can look like.
if ! timeout 20 adb shell true; then echo "::error::The emulator went away during the tests"; status=1; fi
printf 'tests: exit %s\ndevice log: %s\n' "$status" "${lost:-ok}" > "$out/device-log-status.txt"
exit $status
