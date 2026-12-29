#!/bin/bash
source "$LANE/flow.sh"
notes=I8814
open_app "$(ready port)"
give_app ready.json
adb shell cmd uimode night no; sleep 2; phase light "I8814LiveDeviceTest#open" -e i8814Phase "$SIDE-light"
adb shell cmd uimode night yes; sleep 2; phase dark "I8814LiveDeviceTest#open" -e i8814Phase "$SIDE-dark"
adb pull "/sdcard/Android/data/$app/files/i8814/." "$out/" || broken=1
finish
