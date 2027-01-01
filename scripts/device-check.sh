#!/usr/bin/env bash
# Runs the on-device checks at the unfolded and cover sizes of a Galaxy Z Fold 6.
set -u
mkdir -p device-results
app=com.gluform.app.dev.temporary
adb shell getprop ro.product.cpu.abilist
adb install -r device/app.apk || exit 1
adb install -r device/test.apk || exit 1
adb shell settings put secure show_ime_with_hard_keyboard 1
adb shell pm grant $app android.permission.POST_NOTIFICATIONS
# The emulator's own home screen can be slow. Its warnings must not cover the app.
adb shell settings put global hide_error_dialogs 1
adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS > /dev/null
sleep 20
adb logcat -c
failed=0
for shape in unfolded:1856x2160 cover:968x2376; do
  name=${shape%%:*}
  adb shell wm size "${shape##*:}"
  adb shell wm density 420
  sleep 3
  adb shell pm clear $app > /dev/null
  adb shell pm grant $app android.permission.POST_NOTIFICATIONS
  adb shell am instrument -w -e shape "$name" -e class com.gluform.app.DeviceCheck \
    $app.test/androidx.test.runner.AndroidJUnitRunner | tee "device-results/$name.txt"
  grep -q '^OK (' "device-results/$name.txt" || failed=1
  adb pull "/sdcard/Android/data/$app/files/checks" "device-results/$name" || true
  adb shell rm -rf "/sdcard/Android/data/$app/files/checks"
done
adb logcat -d -v time | grep -E 'gluform|AndroidRuntime|DEBUG|ActivityManager.*(ANR|Kill)' | tail -400 > device-results/logcat.txt
# The screens are also in the log, so a reviewer without artifact access can see them.
for f in device-results/*/*.jpg; do
  echo "PICTURE $f"
  base64 -w 3000 "$f" | sed 's/^/PIC:/'
done
exit $failed
