#!/bin/bash
source "$LANE/flow.sh"
notes=I8835
open_app "$(ready port)"
give_app ready.json
adb shell cmd uimode night no; sleep 2; phase light "I8835LiveDeviceTest#open" -e i8835Phase "$SIDE-light" -e i8835Cloud true
adb shell cmd uimode night yes; sleep 2; phase dark "I8835LiveDeviceTest#open" -e i8835Phase "$SIDE-dark" -e i8835Cloud true
# The backend taken for what it is, a server of one's own, whose pages still open in the browser.
adb shell cmd uimode night no; sleep 2; phase own-server "I8835LiveDeviceTest#open" -e i8835Phase "$SIDE-own-server" -e i8835Cloud false
adb pull "/sdcard/Android/data/$app/files/i8835/." "$out/" || broken=1
finish
