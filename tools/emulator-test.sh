#!/usr/bin/env bash
# Startet die App im Android-Emulator und prüft, was sich ohne Android nicht testen lässt:
# Start, Kiosk-Rechte, Anzeige mit echten Abfahrten und dass der Wächter sie zurückholt.
# Aufruf: tools/emulator-test.sh APK
set -euo pipefail
APK=$1
PKG=at.oeffimonitor
mkdir -p emulator

fail() { echo "::error::$1"; adb logcat -d > emulator/logcat.txt; exit 1; }
# U1 Karlsplatz als Beispiel, nicht die Haltestellen vom Tablet
start() { adb shell am start -W -n $PKG/.MainActivity --es rbls 4120; }
in_front() { adb shell dumpsys activity activities | grep -E "mResumedActivity|mFocusedActivity" | grep -q "$PKG/.MainActivity"; }
wait_front() { for _ in $(seq 30); do in_front && return 0; sleep 1; done; return 1; }

adb root; adb wait-for-device
adb install -r "$APK"
adb shell dpm set-device-owner $PKG/.AdminReceiver
adb logcat -c
start
wait_front || fail "App ist nach dem Start nicht vorne."
sleep 40
adb exec-out screencap -p > emulator/anzeige.png
in_front || fail "App ist nach 40 Sekunden nicht mehr vorne."
adb shell dumpsys alarm | grep -q WatchdogReceiver || fail "Der Wächter ist nicht gestellt."
[ "$(adb shell settings get global wifi_sleep_policy | tr -d '\r')" = 2 ] || fail "Die Kiosk-Rechte greifen nicht (WLAN-Einstellung)."

# Wie am Tablet: Kiosk pausiert, dann verlassen. Der Wächter muss die App zurückholen.
adb shell am force-stop $PKG
PREFS=/data/data/$PKG/shared_prefs/settings.xml
# Mit cat zurückschreiben: sed -i legt die Datei neu an, dann gehört sie root und die App liest sie nicht
adb shell "if [ ! -f $PREFS ]; then echo 'settings.xml fehlt'; exit 1; elif grep -q '</map>' $PREFS; then sed 's#</map>#<boolean name=\"kioskPaused\" value=\"true\" /></map>#' $PREFS > /data/local/tmp/s.xml; else sed 's#<map */>#<map><boolean name=\"kioskPaused\" value=\"true\" /></map>#' $PREFS > /data/local/tmp/s.xml; fi && grep -q 'kioskPaused.*value=\"true\"' /data/local/tmp/s.xml && cat /data/local/tmp/s.xml > $PREFS && rm -f /data/local/tmp/s.xml"
start
wait_front || fail "App startet mit pausiertem Kiosk nicht."
sleep 5
adb shell input keyevent KEYCODE_HOME
sleep 3
in_front && fail "Home-Taste geht bei pausiertem Kiosk nicht."
PID=$(adb shell pidof $PKG | tr -d '\r')
adb shell kill -9 "$PID"
sleep 3
in_front && fail "Testaufbau: App ist nach dem Beenden noch vorne."
adb shell am broadcast -n $PKG/.WatchdogReceiver
wait_front || fail "Der Wächter hat die App nicht zurückgeholt."

adb logcat -d > emulator/logcat.txt
if grep -A12 "FATAL EXCEPTION" emulator/logcat.txt; then echo "::error::Die App ist abgestürzt."; exit 1; fi
if grep -A6 "ANR in $PKG" emulator/logcat.txt; then echo "::error::Die App hat nicht reagiert (ANR)."; exit 1; fi
echo "Alles in Ordnung."
