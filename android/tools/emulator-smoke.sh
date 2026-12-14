#!/usr/bin/env bash
# Runs inside the CI emulator: install the APK, launch it, press PLAY, take screenshots.
# Screenshots are saved to android/build/screens and printed as base64 between markers
# so they can be read back from the job log.
set -u
OUT=android/build/screens
mkdir -p "$OUT"
APK=$(ls android/app/build/outputs/apk/debug/*.apk | head -1)

adb wait-for-device
adb shell settings put system accelerometer_rotation 0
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
  adb exec-out screencap -p > "$OUT/$1.png"
  echo "=====BEGIN $1.png====="
  base64 -w 0 "$OUT/$1.png"; echo
  echo "=====END $1.png====="
}

shot 01-launch
adb shell input tap $(to_px 497 365)      # PLAY/STOP
sleep 3
shot 02-playing
adb shell input tap $(to_px 497 365)

echo "----- app log -----"
adb logcat -d -s AndroidRuntime:E jc303:V DEBUG:V libc:F | tail -80
if adb logcat -d | grep -q "FATAL EXCEPTION\|Fatal signal"; then
  echo "::error::JC303 crashed on the emulator"
  exit 1
fi
adb shell pidof com.midilab.jc303 >/dev/null || { echo "::error::JC303 is not running"; exit 1; }
echo "app is running"
