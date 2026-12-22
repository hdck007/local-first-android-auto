#!/bin/bash
# Speaks commands at the emulator's mic and prints heard->routed->done times.
adb shell am start -a android.settings.SETTINGS >/dev/null; sleep 3
adb logcat -c
for c in "scroll down" "scroll up" "tap display" "go back" "open chrome" "go home" "open settings" "scroll down"; do
  say -v Samantha "$c"; sleep 4
done
adb logcat -d -s NeedleTrace:I | python3 "$(dirname "$0")/parse.py"
