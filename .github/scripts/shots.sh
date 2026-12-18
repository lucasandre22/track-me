#!/usr/bin/env bash
# Runs inside the emulator: installs the debug APK and captures screenshots of the real app.
set -ex
P=com.lucas.trackme
mkdir -p shots
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant $P android.permission.ACCESS_FINE_LOCATION
adb shell pm grant $P android.permission.POST_NOTIFICATIONS || true
shot() { adb exec-out screencap -p > "shots/$1.png"; }
adb shell am start -n $P/.MainActivity; sleep 5
shot 1-inicial
adb shell am force-stop $P
cat > cfg.xml <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
<string name="url">https://track.example.com</string>
<string name="token">demo</string>
<string name="name">Lucas</string>
<string name="slug">Ab3dEf9GhIjK</string>
<string name="icon">bike</string>
<string name="mode">eco</string>
</map>
XML
adb push cfg.xml /data/local/tmp/cfg.xml
adb shell "run-as $P sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/cfg.xml shared_prefs/cfg.xml'"
adb shell am start -n $P/.MainActivity; sleep 4
shot 2-configurado
adb shell input swipe 540 1900 540 500 300; sleep 1
shot 3-rolado
adb shell uiautomator dump /sdcard/u.xml; adb pull /sdcard/u.xml u.xml
read X Y < <(python3 - <<'PY'
import re
m=re.search(r'text="Iniciar"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',open("u.xml").read())
a=list(map(int,m.groups())); print((a[0]+a[2])//2,(a[1]+a[3])//2)
PY
)
adb shell input tap $X $Y; sleep 4
shot 4-rodando
