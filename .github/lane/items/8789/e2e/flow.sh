#!/bin/bash
source "$LANE/flow.sh"
open_app "$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["port"])' "$STACK/ready.json")"
give_app ready.json
adb shell cmd uimode night no; phase light-menu "PeopleMentionLiveDeviceTest#menu" -e phase light
adb shell cmd uimode night yes; phase dark-menu "PeopleMentionLiveDeviceTest#menu" -e phase dark
adb shell cmd uimode night no
phase light-deleted "PeopleMentionLiveDeviceTest#deleted" -e phase light
phase light-picked "PeopleMentionLiveDeviceTest#picked" -e phase light
adb logcat -d -v brief -s PeopleMentionLive:I | grep PeopleMentionLive > "$out/notes.txt"
adb pull "/sdcard/Android/data/$app/files/people-mention/." "$out/" || broken=1
finish
