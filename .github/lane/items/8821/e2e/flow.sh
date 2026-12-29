#!/bin/bash
# On the base only the form runs: what this change is about. On the head, voice input in the Inbox as a whole.
source "$LANE/flow.sh"
notes=InboxVoiceLive
open_app "$(ready port)"
give_app ready.json
adb shell pm revoke "$app" android.permission.RECORD_AUDIO || exit 1  # So that Android's own dialog asks for it, as the first time.
voice() { phase "$1" "InboxVoiceLiveDeviceTest#$2" -e phase "$SIDE-$1"; }
adb shell cmd uimode night no; sleep 2
if [ "$SIDE" = head ]; then
  voice light answer
  adb shell cmd uimode night yes; sleep 2
  voice dark answer
  adb shell cmd uimode night no; sleep 2
  voice arrow arrow
  voice leaving leaving
  voice waits waits
fi
voice form form
if [ "$SIDE" = head ]; then
  adb shell cmd uimode night yes; sleep 2
  voice waiting-dark waiting
  adb shell cmd uimode night no; sleep 2
fi
adb pull "/sdcard/Android/data/$app/files/inbox-voice/." "$out/" || broken=1
finish
