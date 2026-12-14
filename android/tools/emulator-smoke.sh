#!/usr/bin/env bash
# Runs inside the CI emulator: install the APK, launch it, press PLAY, take screenshots.
# Screenshots are saved to android/build/screens and printed as base64 between markers
# so they can be read back from the job log.
set -u
OUT=android/build/screens
mkdir -p "$OUT"
APK=$(ls android/app/build/outputs/apk/debug/*.apk | head -1)

adb wait-for-device
# keep system dialogs (the launcher's "isn't responding", the full-screen tip) off the screenshots
adb shell settings put global hide_error_dialogs 1
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell settings put system accelerometer_rotation 0
sleep 20   # let the launcher settle after boot
adb install -r -g "$APK"
adb logcat -c
adb shell am start -W -n com.midilab.jc303/.MainActivity
sleep 8

# the panel is 930x540 virtual units, scaled to fit and centred
read -r W H < <(adb shell dumpsys window displays | grep -o 'cur=[0-9]*x[0-9]*' | head -1 | sed 's/cur=//; s/x/ /')
if [ "$W" -lt "$H" ]; then T=$W; W=$H; H=$T; fi
echo "display (landscape): ${W}x${H}"
to_px() {  # virtual x y -> screen x y
  awk -v vx="$1" -v vy="$2" -v w="$W" -v h="$H" 'BEGIN {
    s = w / 930; if (h / 540 < s) s = h / 540;
    ox = (w - 930 * s) / 2; oy = (h - 540 * s) / 2;
    printf "%d %d", ox + vx * s, oy + vy * s }'
}

shot() {
  adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1
  sleep 1
  adb exec-out screencap -p > "$OUT/$1.png"
  echo "=====BEGIN $1.png====="
  base64 -w 0 "$OUT/$1.png"; echo
  echo "=====END $1.png====="
}

shot 01-launch
adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null 2>&1
adb shell input tap $(to_px 497 365)      # PLAY/STOP
sleep 3
shot 02-playing
adb shell input tap $(to_px 497 365)      # stop

# WASP: the button beside the logo, then PLAY, EDIT and SLOTS
adb shell input tap $(to_px 835 46)
sleep 2
shot 03-wasp-main
adb shell input tap $(to_px 262 28)       # WASP play
sleep 3
shot 04-wasp-playing
adb shell input tap $(to_px 752 28)       # EDIT
sleep 2
shot 05-wasp-edit
adb shell input tap $(to_px 862 28)       # SLOTS
adb shell input tap $(to_px 90 130)       # store in A1
sleep 2
shot 06-wasp-slots
adb shell input tap $(to_px 262 28)       # stop

echo "----- app log -----"
adb logcat -d -s AndroidRuntime:E jc303:V DEBUG:V libc:F | tail -80
if adb logcat -d | grep -q "FATAL EXCEPTION\|Fatal signal"; then
  echo "::error::JC303 crashed on the emulator"
  exit 1
fi
adb shell pidof com.midilab.jc303 >/dev/null || { echo "::error::JC303 is not running"; exit 1; }
echo "app is running"
