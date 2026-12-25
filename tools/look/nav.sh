#!/bin/bash
# Screenshots of the navigation page on the emulator (.github/workflows/nav-screens.yml).
P=com.openlauncher.app
shot() { adb exec-out screencap -p > "shots/$1.png" < /dev/null; }
page() { adb shell am start -n $P/.MainActivity --es mmi_page "$1" > /dev/null < /dev/null; }
mkdir -p shots
adb root; sleep 3; adb wait-for-device
adb shell wm size 1280x800; adb shell wm density 160
adb install -r -g app/build/outputs/apk/release/*.apk
adb shell appops set $P WRITE_SETTINGS allow
adb shell cmd package set-home-activity $P/.MainActivity
page HOME; sleep 8
page NAV; sleep 5; shot 0-no-map
D=/sdcard/Android/data/$P/files/map
adb shell mkdir -p $D
for f in map/egypt*; do adb push "$f" $D/ > /dev/null; done
adb shell am force-stop $P
# A real road out of Tahrir, one point a second at 50 km/h (the emulator takes metres a second).
drive=tools/look/drive.txt
at() { adb emu geo fix "$1" "$2" 25 12 "${3:-14}" > /dev/null < /dev/null; }
press() { # the button with this text
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null; adb pull /sdcard/ui.xml shots/ui.xml > /dev/null
  xy=$(python3 -c "
import re,sys
m=re.search(r'text=\"'+sys.argv[1]+r'\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]',open('shots/ui.xml',encoding='utf-8').read())
print((int(m[1])+int(m[3]))//2,(int(m[2])+int(m[4]))//2) if m else sys.exit(1)" "$1") && adb shell input tap $xy
}
at $(head -1 $drive) 0
page HOME; sleep 5; page NAV; sleep 8; at $(head -1 $drive) 0; sleep 4; shot 1-standing
# Hold a finger on the map: the page of that place, then Start.
adb shell input swipe 760 130 760 130 1200; sleep 3; shot 2-place
press Start || echo "no Start button"; sleep 6; shot 3-route
frames() { adb shell dumpsys gfxinfo $P | grep -E "Total frames|Janky|percentile"; adb shell dumpsys gfxinfo $P reset > /dev/null; }
frames > /dev/null; sleep 10; echo "standing, 10 s:"; frames
i=0
while read -r lon lat; do
  at "$lon" "$lat"; sleep 1; i=$((i+1))
  case $i in 10|25|40|60|80) shot "4-drive-$i";; esac
done < $drive
echo "driving:"; frames
adb logcat -d | grep -E "FATAL|AndroidRuntime|MapRenderer|NavMap|glError" | tail -80 > shots/log.txt
adb shell cmd uimode night yes; adb shell am force-stop $P; page HOME; sleep 4; page NAV; sleep 8; shot 4-again
true
