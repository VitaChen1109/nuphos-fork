#!/bin/bash
source "$LANE/flow.sh"
notes=I8815
open_app "$(ready port)"
# The device test turns the computer's screen, or the computer, off and on through the stack.
control=$(ready controlPort) && adb reverse "tcp:$control" "tcp:$control" || exit 1
give_app ready.json
screens() {
  local look=$1 screen; shift
  for screen in "$@"; do phase "$look-$screen" "I8815LiveDeviceTest#open" -e i8815Phase "$SIDE-$look" -e i8815Case "$screen"; done
}
adb shell cmd uimode night no; sleep 2
screens light card-refused card-dropped computer-dropped card-offline card-frozen
adb shell cmd uimode night yes; sleep 2
if [ "$SIDE" = base ]; then
  screens dark card-refused card-offline card-frozen
else
  screens dark card-refused card-dropped computer-dropped card-offline card-frozen
  # A small phone: the words, Try again and Take over still fit.
  adb shell cmd uimode night no; adb shell wm size 320x640; adb shell wm density 160; sleep 5
  screens small card-refused card-offline card-frozen
fi
adb pull "/sdcard/Android/data/$app/files/i8815/." "$out/" || broken=1
finish
