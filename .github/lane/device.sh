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
properties=("-Pandroid.testInstrumentationRunnerArguments.class=$chosen")
for pair in "$@"; do properties+=("-Pandroid.testInstrumentationRunnerArguments.$pair"); done
./gradlew --no-daemon :app:connectedDebugAndroidTest "${properties[@]}"
status=$?
# Why the app died, which the results leave out.
if [ $status -ne 0 ]; then timeout 20 adb logcat -b crash -d > "$out/crash.txt" || true; fi
# An emulator that went away by itself, which a failed test can look like.
if ! timeout 20 adb shell true; then echo "::error::The emulator went away during the tests"; status=1; fi
exit $status
