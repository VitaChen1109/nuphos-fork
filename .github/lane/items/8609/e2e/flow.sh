#!/bin/bash
source "$LANE/flow.sh"
notes=I8609
open_app "$(ready port)"
give_app ready.json
wait_for() { for _ in $(seq "$2"); do [ -s "$1" ] && return 0; sleep 1; done; echo "::error::No ${1##*/} within $2 s"; return 1; }
# A new conversation whose command is already running. The phone cannot write here: its STOP line ends the command.
look() {
  local name=$1 watcher
  touch "$STACK/want-$name"; wait_for "$STACK/chat-$name" 120 || { broken=1; return; }
  (until grep -q "I8609 *: STOP $SIDE-$name" "$device_log"; do sleep 1; done; touch "$STACK/stop") & watcher=$!
  phase "$name" "I8609LiveDeviceTest#open" -e i8609Phase "$SIDE-$name" -e i8609Chat "$(cat "$STACK/chat-$name")"
  kill "$watcher" 2>/dev/null; touch "$STACK/stop"
  # The backend sent output on both sides, so an empty row on the base is the app's doing.
  if wait_for "$STACK/frames-$name.txt" 30; then cp "$STACK/frames-$name.txt" "$out/"; cat "$STACK/frames-$name.txt"; else broken=1; return; fi
  grep -q '^output frames sent [1-9]' "$STACK/frames-$name.txt" || { echo "::error::The backend sent no output"; broken=1; }
}
adb shell cmd uimode night no; sleep 2; look light
adb shell cmd uimode night yes; sleep 2; look dark
adb pull "/sdcard/Android/data/$app/files/i8609/." "$out/" || broken=1
finish
