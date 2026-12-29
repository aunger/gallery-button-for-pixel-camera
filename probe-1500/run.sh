#!/usr/bin/env bash
# Drives the writer through each scenario while the observer logs what it can see.
set -euo pipefail
cd "$(dirname "$0")"
adb() { "$ANDROID_HOME/platform-tools/adb" "$@"; }
mark() { adb shell log -t PROBE "'=== $*'"; }
writer() {
  adb shell am start -n probe.writer/.W --es cmd "$1" > /dev/null
  sleep "$2"
}

api="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
adb logcat -G 8M
adb install -r -g out/writer.apk
adb install -r -g out/observer.apk
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard || true

start_observer() {
  adb shell am force-stop probe.observer
  adb shell am start-foreground-service -n probe.observer/.O > /dev/null
  sleep 4
}

mark "API $api: VIDEO, row made in preview, observer can read video"
start_observer
writer prepare 6
mark "tap record"
writer start-video 6
mark "pause"
writer pause 5
mark "resume"
writer resume 5
mark "stop"
writer stop 6

mark "API $api: TIME LAPSE, row made at the tap, no audio"
start_observer
writer prepare 0
writer start-timelapse 10
mark "stop"
writer stop 6

if [[ "$api" -ge 33 ]]; then
  adb shell pm revoke probe.observer android.permission.READ_MEDIA_VIDEO
  mark "API $api: VIDEO again, observer has READ_MEDIA_IMAGES only"
  start_observer
  writer prepare 4
  mark "tap record"
  writer start-video 5
  mark "stop"
  writer stop 4
fi

adb logcat -d -v time -s PROBE:V AndroidRuntime:E | tee /tmp/probe.log
grep -q 'OBSERVER poll' /tmp/probe.log
