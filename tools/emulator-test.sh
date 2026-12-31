#!/usr/bin/env bash
# Runs inside the emulator job:
# 1. installs the debug APK, starts an Online party with the test beat and joins it from three headless browsers
# 2. restarts the app in each party mode, reads what it sees about its networks and screenshots the Invite tab
set -uo pipefail
PKG=com.saath.app.debug
ACT="$PKG/com.saath.app.MainActivity"
mkdir -p screens

fail() {
  echo "::error::$1"
  echo "----- app process: $(adb shell pidof "$PKG" || echo 'not running') -----"
  echo "----- crash log -----"
  adb logcat -d -b crash | tail -80
  echo "----- process deaths -----"
  adb logcat -d -b events | grep -E "am_(kill|proc_died|crash|anr)" | grep -i saath | tail -20
  echo "----- app, WebView and system log -----"
  adb logcat -d | grep -E "Saath|saath|chromium|cr_|Render process|AndroidRuntime|FATAL|lowmemorykiller|lmkd|ActivityManager: (Killing|Process .* has died)" | tail -150
  exit 1
}

wait_server() {
  for i in $(seq 1 30); do
    sleep 2
    adb forward tcp:8080 tcp:8080 >/dev/null 2>&1
    if curl -sf "http://127.0.0.1:8080/info?token=AUTOTEST" >/tmp/info.json; then return 0; fi
  done
  return 1
}

adb install -r -g saath-debug.apk || fail "APK did not install"
adb shell settings put system screen_off_timeout 600000
adb shell svc power stayon true
adb logcat -c

echo "=== Online party + three browser listeners ==="
adb shell am start -n "$ACT" --ez autotest true || fail "App did not start"
wait_server || fail "The app's party server never answered"
cat /tmp/info.json; echo
adb shell pidof "$PKG" >/dev/null || fail "The app crashed after starting"
python tools/e2e/e2e_listeners.py --base http://127.0.0.1:8080 --token AUTOTEST || fail "Listener test against the app failed"
adb shell pidof "$PKG" >/dev/null || fail "The app crashed during the test"

echo "=== Each party mode: network detection and the Invite screen ==="
for MODE in online own quick quick quick quick; do
  adb shell am force-stop "$PKG"
  sleep 1
  adb shell am start -n "$ACT" --es automode "$MODE" >/dev/null || fail "App did not start in $MODE mode"
  wait_server || fail "$MODE mode: the party server never answered"
  sleep 6
  adb exec-out screencap -p >"screens/$MODE.png"
  echo "SCREEN-$MODE-BEGIN"; base64 -w0 "screens/$MODE.png"; echo; echo "SCREEN-$MODE-END"
  got=""
  for t in 1 2 3 4 5 6; do
    adb forward tcp:8080 tcp:8080 >/dev/null 2>&1
    if curl -sf --max-time 5 "http://127.0.0.1:8080/diag?token=AUTOTEST" >"screens/$MODE.json"; then got=1; break; fi
    echo "  $MODE: network details not answered (try $t), app process: $(adb shell pidof "$PKG" || echo none)"
    sleep 3
  done
  [ -n "$got" ] || fail "$MODE mode: no network details"
  python - "$MODE" "screens/$MODE.json" <<'EOF' || fail "$MODE mode: network check failed"
import json, re, sys
mode, path = sys.argv[1], sys.argv[2]
s = json.load(open(path))
print('mode:', mode)
print('  hotspot:', s.get('hotspot'))
print('  wifi address:', s.get('wifiIp'), '| party address:', s.get('ip'))
print('  candidates:', s.get('candidates'))
for n in s.get('netNotes') or []:
    print('   -', n)
ok = True
found_iface = any(re.search(r'\d+\.\d+\.\d+\.\d+', n) for n in s.get('netNotes') or [])
if not found_iface:
    print('::error::Android showed the app no network interface addresses at all'); ok = False
if mode == 'online' and not s.get('ip'):
    print('::error::online mode has no address'); ok = False
# the emulator has no real hotspot, so these are reported but don't block a release
if mode == 'own' and not s.get('ip'):
    print('::warning::my-hotspot mode found no non-Wi-Fi address on the emulator')
if mode == 'own' and s.get('ip') and s.get('ip') == s.get('wifiIp'):
    print('::error::my-hotspot mode offered the Wi-Fi client address'); ok = False
sys.exit(0 if ok else 1)
EOF
  adb shell pidof "$PKG" >/dev/null || fail "The app crashed in $MODE mode"
done

echo "----- app log (screen rebuilds, hotspot, party starts) -----"
adb logcat -d | grep -E " Saath|Render process" | tail -40
echo "Emulator test passed"
