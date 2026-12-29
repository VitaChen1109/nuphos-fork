# Sourced by an item's flow script, which runs on the booted emulator from the repository's root.
#   open_app <port>                               the built app, installed, with its fixed address leading to the backend
#   give_app <file>                               copies $STACK/<file> into the app's own files, by stdin so it is on no command line
#   phase <name> <Class#test> [am arguments]...   runs one device test and records it; check.py wants every phase of the item
#   finish                                        ends the script; call it last
set -uo pipefail
app=ai.nuphos.android out="$RUNNER_TEMP/live" STACK="$E2E_ARTIFACTS" apks=apps/android/app/build/outputs/apk
mkdir -p "$out"; : > "$out/phases.tsv"; broken=0
open_app() {
  adb reverse "tcp:$DEVICE_API_PORT" "tcp:$1" && adb install -r -g "$apks/debug/app-debug.apk" &&
    adb install -r -t "$apks/androidTest/debug/app-debug-androidTest.apk" || exit 1
}
give_app() { adb shell "run-as $app sh -c 'mkdir -p files && cat > files/$1'" < "$STACK/$1" || exit 1; }
phase() {
  local name=$1 test=$2 log="$out/$1.log" started=$SECONDS word=FAIL; shift 2
  timeout 600 adb shell am instrument -w -e class "$app.$test" "$@" "$app.test/androidx.test.runner.AndroidJUnitRunner" > "$log" 2>&1
  if grep -q '^OK (1 test)' "$log"; then word=PASS; else head -30 "$log"; broken=1; fi
  printf '%s\t%s\t%s\n' "$name" "$word" "$((SECONDS - started))" | tee -a "$out/phases.tsv"
}
finish() {
  if ! timeout 20 adb shell true; then echo "::error::The emulator went away during the flow"; broken=1; fi
  exit "$broken"
}
