#!/usr/bin/env bash
# Build TV Nudge, install it on the TV over adb, grant what it needs and start it.
# Run it again after changing the code or config.json.
#
#   ./install.sh
#
# Needs Wireless debugging switched on on the TV, plus jq, adb, Homebrew's openjdk@17 and the
# Android command-line tools (SDK platform 34, build-tools 34.0.0).
set -euo pipefail
cd "$(dirname "$0")"
PKG=local.tvnudge

[ -f config.json ] || { echo "config.json is missing: copy config.example.json and fill it in." >&2; exit 1; }
TV_IP=$(jq -er .tv_ip config.json)
ADB_NAME=$(jq -er .adb_mdns_name config.json)

export JAVA_HOME="${JAVA_HOME:-$(brew --prefix openjdk@17)/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
./gradlew -q assembleDebug

# The connect port changes every time Wireless debugging is switched on, so look it up.
PORT=$( (dns-sd -L "$ADB_NAME" _adb-tls-connect._tcp local. & sleep 5; kill $!) 2>/dev/null \
  | grep -o 'local\.:[0-9]*' | cut -d: -f2 | head -1)
[ -n "$PORT" ] || { echo "TV not found: switch on Wireless debugging on the TV and run again." >&2; exit 1; }
adb connect "$TV_IP:$PORT" >/dev/null
tv() { adb -s "$TV_IP:$PORT" "$@"; }

tv install -r app/build/outputs/apk/debug/app-debug.apk

# Draw over other apps (Android TV has no settings screen for this).
tv shell appops set $PKG SYSTEM_ALERT_WINDOW allow
tv shell pm grant $PKG android.permission.POST_NOTIFICATIONS
# Turn the screen on from standby (/wake).
tv shell appops set $PKG TURN_SCREEN_ON allow
# Keep the background service from being put to sleep.
tv shell dumpsys deviceidle whitelist +$PKG >/dev/null

# Accessibility service, used only to put the TV to sleep after a lock. Keep any that are already enabled.
SVC=$PKG/$PKG.SleepService
CURRENT=$(tv shell settings get secure enabled_accessibility_services | tr -d '\r')
case "$CURRENT" in
  *"$SVC"*) ;;
  null|"") tv shell settings put secure enabled_accessibility_services "$SVC" ;;
  *) tv shell settings put secure enabled_accessibility_services "$CURRENT:$SVC" ;;
esac
tv shell settings put secure accessibility_enabled 1

# Right after an install the first start request is sometimes dropped, so ask until the app answers.
for attempt in 1 2 3 4 5; do
  tv shell am start-foreground-service -n $PKG/.NudgeService >/dev/null
  sleep 2
  if ./nudge status 2>/dev/null; then exit 0; fi
done
echo "Installed, but the app is not answering on the port from config.json." >&2
exit 1
