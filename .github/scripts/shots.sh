#!/usr/bin/env bash
# Runs inside the emulator: installs the debug APK and captures screenshots of the real app.
set -ex
P=com.lucas.trackme
mkdir -p shots
adb install -r current.apk
adb shell am start -n $P/.MainActivity; sleep 8
says() { adb shell uiautomator dump /sdcard/u.xml; adb pull /sdcard/u.xml u.xml; grep -q "$1" u.xml; }
curl -s https://api.github.com/rate_limit | grep -A5 '"core"'  # the emulator shares this address, and its 60 checks/h
adb logcat -d -s trackme
says Servidor || says SERVIDOR
if says baixar; then echo "offers an update to the newest version"; exit 1; fi
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant $P android.permission.ACCESS_FINE_LOCATION
adb shell pm grant $P android.permission.POST_NOTIFICATIONS || true
adb shell dumpsys deviceidle whitelist +$P  # skips the battery-optimization dialog
shot() { adb exec-out screencap -p > "shots/$1.png"; }
adb shell am start -n $P/.MainActivity; sleep 8
shot 1-inicial; adb logcat -d -s trackme
says baixar  # old version: the update card must show, and its button must open the download
read X Y < <(python3 - <<'PY'
import re
m=re.search(r'text="baixar"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',open("u.xml").read())
a=list(map(int,m.groups())); print((a[0]+a[2])//2,(a[1]+a[3])//2)
PY
)
adb logcat -c; adb shell input tap $X $Y; sleep 3
adb logcat -d | grep "act=android.intent.action.VIEW dat=https://github.com"
adb shell am force-stop $P
cat > cfg.xml <<'XML'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
<string name="url">https://track.example.com</string>
<string name="token">demo</string>
<string name="name">Lucas</string>
<string name="slug">Ab3dEf9GhIjK</string>
<string name="icon">bike</string>
<string name="mode">std</string>
</map>
XML
adb push cfg.xml /data/local/tmp/cfg.xml
adb shell "run-as $P sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/cfg.xml shared_prefs/cfg.xml'"
adb shell am start --activity-clear-task -n $P/.MainActivity; sleep 4  # the browser is still on top of the app's task
shot 2-configurado
down() { for _ in 1 2 3; do adb shell input swipe 540 1900 540 400 300; sleep 1; done; }
down
shot 3-rolado
adb shell uiautomator dump /sdcard/u.xml; adb pull /sdcard/u.xml u.xml
read X Y < <(python3 - <<'PY'
import re
m=re.search(r'text="Iniciar"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',open("u.xml").read())
a=list(map(int,m.groups())); print((a[0]+a[2])//2,(a[1]+a[3])//2)
PY
)
adb shell input tap $X $Y; sleep 4
down; shot 4-rodando
at() { for _ in $(seq "$3"); do adb emu geo fix "$1" "$2"; sleep 5; done; }
at -49.2733 -25.4284 42  # 3.5 min in one spot: must report "parado"
shot 5-parado
says economizando
at -49.2733 -25.4266 16  # 200 m away: must leave the still mode
shot 6-andando
says 'último ponto'
if says economizando; then echo "still mode did not end"; exit 1; fi
