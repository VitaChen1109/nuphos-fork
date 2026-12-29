#!/bin/bash
source "$LANE/flow.sh"
notes=I8665
open_app "$(ready port)"
give_app ready.json
# Every message has a number of its own, so that no trial can take an earlier one for the new one.
number=100
memory() {
  local name=$1 trials=$2 later=$3; shift 3
  phase "$name" "I8665LiveDeviceTest#keptInMemory" -e i8665Phase "$SIDE-$name" -e i8665From "$number" -e i8665Trials "$trials" -e i8665Later "$later" "$@"
  number=$((number + trials + later + 1))
}
away() {
  local name=$1 trials=$2 once=$3; shift 3
  phase "$name" "I8665LiveDeviceTest#afterAnotherWorkspace" -e i8665Phase "$SIDE-$name" -e i8665From "$number" -e i8665Trials "$trials" -e i8665AtOnce "$once" "$@"
  number=$((number + trials + once + 1))
}
timeout 30 adb shell cmd uimode night no; sleep 3
# The base already does these right.
if [ "$SIDE" = head ]; then
memory normal 10 5
# Each phase is a process of its own: the chat is only what the last one kept on the device.
for i in 1 2 3; do
  phase "disk$i" "I8665LiveDeviceTest#keptOnDisk" -e i8665Phase "$SIDE-disk$i" -e i8665From "$number"
  number=$((number + 1))
done
# A round trip of 1.5 s, with pictures of the first two trials.
memory slow-light 10 0 -e i8665Net slow -e i8665Pictures 2
timeout 30 adb shell cmd uimode night yes; sleep 3
memory slow-dark 2 0 -e i8665Net slow -e i8665Pictures 2
timeout 30 adb shell cmd uimode night no; sleep 3
fi
# A message arrives while the person is in another workspace.
away switch 5 3 -e i8665Wait 2000
away switch-light 2 0 -e i8665Wait 8000 -e i8665Net slow -e i8665Pictures 2
timeout 30 adb shell cmd uimode night yes; sleep 3
away switch-dark 2 0 -e i8665Wait 8000 -e i8665Net slow -e i8665Pictures 2
timeout 30 adb shell cmd uimode night no; sleep 3
# Each is a process of its own, as the disk phases are.
for i in 1 2 3; do
  phase "retry$i" "I8665LiveDeviceTest#afterARefusedRead" -e i8665Phase "$SIDE-retry$i" -e i8665From "$number"
  number=$((number + 1))
done
timeout 180 adb pull "/sdcard/Android/data/$app/files/i8665a/." "$out/" || broken=1
finish
