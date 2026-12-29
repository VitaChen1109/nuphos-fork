# Sourced by an item's flow script, which runs on the booted emulator from the repository's root.
#   ready <key>                                   a value of the stack's ready.json
#   open_app <port>                               the built app, installed, with its fixed address leading to the backend
#   give_app <file>                               copies $STACK/<file> into the app's own files, by stdin so it is on no command line
#   phase <name> <Class#test> [am arguments]...   runs one device test and records it; check.py wants every phase of the item
#   finish                                        ends the script; call it last
# Sourcing it hides Android's "isn't responding" and "keeps stopping" windows, which cover the app whichever app they are about, and
# records the whole device log. That log is not uploaded: check.py reads it, and an ANR or a crash of our own app fails the run.
# With notes=<log tag> set before open_app, what a phase logs under that tag is kept in <name>-notes.txt for the item's `expect`.
set -uo pipefail
app=ai.nuphos.android out="$RUNNER_TEMP/live" STACK="$E2E_ARTIFACTS" apks=apps/android/app/build/outputs/apk
device_log="$RUNNER_TEMP/device-log.txt"
mkdir -p "$out"; : > "$out/phases.tsv"; broken=0
timeout 30 adb shell settings put global hide_error_dialogs 1
hidden=$(timeout 30 adb shell settings get global hide_error_dialogs | tr -d '\r')
if [ "$hidden" != 1 ]; then echo "::error::hide_error_dialogs is '$hidden', not 1"; exit 1; fi
# Larger than the default before the recorder starts, so that a busy boot does not push lines out before they are read.
timeout 30 adb logcat -G 16M || { echo "::error::The device log's buffers cannot be made larger"; exit 1; }
adb logcat -b main,system,crash -v threadtime > "$device_log" 2>/dev/null < /dev/null & recorder=$!
trap 'kill "$recorder" 2>/dev/null' EXIT
# logged <text>: the line has reached the record, which it can only do once the recorder has read what came before it.
logged() { grep -q "lane-log *: $1" "$device_log"; }
for _ in $(seq 30); do timeout 20 adb shell log -p i -t lane-log "recorder starts"; sleep 1; logged "recorder starts" && break; done
timeout 20 adb shell log -p i -t lane-log "flow begins"  # Once: check.py takes exactly one.
for _ in $(seq 30); do logged "flow begins" && break; sleep 1; done
logged "flow begins" || { echo "::error::The device log is not being recorded, so the flow does not start"; exit 1; }
# The setting does not close a window that is already open, such as one from while the emulator booted.
close_windows() {
  local windows
  for _ in 1 2 3 4 5; do
    timeout 30 adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS > /dev/null; sleep 2
    windows=$(timeout 30 adb shell dumpsys window windows | grep -E 'Window #[0-9]+ ')
    if [ -n "$windows" ] && ! grep -E 'Application (Not Responding|Error): ' <<< "$windows"; then return 0; fi
  done
  echo "::error::An error window stays open, or the open windows cannot be read"; return 1
}
ready() { python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]])' "$STACK/ready.json" "$1"; }
open_app() {
  timeout 30 adb reverse "tcp:$DEVICE_API_PORT" "tcp:$1" && timeout 180 adb install -r -g "$apks/debug/app-debug.apk" &&
    timeout 180 adb install -r -t "$apks/androidTest/debug/app-debug-androidTest.apk" && close_windows || exit 1
}
give_app() { timeout 30 adb shell "run-as $app sh -c 'mkdir -p files && cat > files/$1'" < "$STACK/$1" || exit 1; }
phase() {
  local name=$1 test=$2 log="$out/$1.log" started=$SECONDS word=FAIL marked=1 mark="lane-phase $1 begins"; shift 2
  if [ -n "${notes:-}" ]; then timeout 20 adb shell log -p i -t "$notes" "$mark" || marked=; fi
  timeout 600 adb shell am instrument -w -e class "$app.$test" "$@" "$app.test/androidx.test.runner.AndroidJUnitRunner" > "$log" 2>&1
  if grep -q '^OK (1 test)' "$log"; then word=PASS; else head -30 "$log"; broken=1; fi
  if [ -n "${notes:-}" ]; then  # Only what follows this phase's own mark: without it nothing is kept, and the check fails.
    # Without a time limit, `adb logcat` waits for a device that has gone until the job's own limit ends it, with nothing kept.
    timeout 60 adb logcat -d -v brief -s "$notes:I" | tr -d '\r' |
      awk -v mark="$mark" 'index($0, mark) { kept = ""; on = 1; next } on { kept = kept $0 "\n" } END { printf "%s", kept }' > "$out/$name-notes.txt" && [ -n "$marked" ] ||
      { echo "::error::What the phase $name logged cannot be read"; word=FAIL; broken=1; }
  fi
  printf '%s\t%s\t%s\n' "$name" "$word" "$((SECONDS - started))" | tee -a "$out/phases.tsv"
  # No later phase can run without the device. Ending here keeps what there is, and how the emulator ended.
  if [ "$word" = FAIL ] && ! timeout 20 adb shell true; then echo "::error::The device went away during the phase $name"; finish; fi
}
finish() {
  if ! timeout 20 adb shell true; then echo "::error::The emulator went away during the flow"; broken=1; fi
  timeout 20 adb shell log -p i -t lane-log "flow ends"  # Without it in the record, check.py does not take the record as whole.
  for _ in $(seq 10); do logged "flow ends" && break; sleep 1; done
  exit "$broken"
}
