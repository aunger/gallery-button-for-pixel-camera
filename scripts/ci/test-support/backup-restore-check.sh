#!/usr/bin/env bash
# backup-restore-check.sh: back up GB4PC's prefs on a connected device, wipe the app, restore, and
# check which prefs files came back (issues #1431, #1432, #1433, for PR #1430 and issue #1235).
#
# It seeds both prefs files with known values through `run-as`, so the app's debug build must be
# installed. It then runs the local transport's backup and restore, and reads the files back. It
# tests what the backup rules decide, which files travel, not what the app does with them after.
#
# Usage:
#   scripts/ci/test-support/backup-restore-check.sh <adb> <mode> <expect>
#
# Arguments:
#   <adb>     Path to the adb binary.
#   <mode>    cloud           an ordinary backup and restore. On API 31+ this is the
#                             <cloud-backup> section of data_extraction_rules.xml; on API 30 it
#                             is backup_rules.xml (android:fullBackupContent).
#             device-transfer the same, with the local transport told it is a device transfer
#                             (is_device_transfer=true), so the <device-transfer> section applies.
#   <expect>  excluded        gb4pc_install_prefs.xml must not come back, the rules' intent.
#             restored        gb4pc_install_prefs.xml must come back. Used against a build whose
#                             rules drop that section's exclusion, to show the mode reaches that
#                             section: an "excluded" result alone cannot, since both sections
#                             exclude the same file.
#
# In both cases gb4pc_prefs.xml must come back, or the run fails: a backup that captured nothing
# would otherwise pass "excluded" vacuously.
#
# Exits 0 when the files are as <expect> says, 1 when they are not, 2 on a usage error. Every adb
# call has a time limit, and a step that runs out of time is named.

set -uo pipefail

if [[ $# -ne 3 ]]; then
  echo "usage: $0 <adb> <cloud|device-transfer> <excluded|restored>" >&2
  exit 2
fi
ADB="$1"
MODE="$2"
EXPECT="$3"
[[ "$MODE" == cloud || "$MODE" == device-transfer ]] || { echo "unknown mode: $MODE" >&2; exit 2; }
[[ "$EXPECT" == excluded || "$EXPECT" == restored ]] || { echo "unknown expectation: $EXPECT" >&2; exit 2; }

PKG=com.gb4pc
PREFS=gb4pc_prefs.xml
INSTALL_PREFS=gb4pc_install_prefs.xml
TRANSPORT=com.android.localtransport/.LocalTransport
TRANSFER_PARAM=backup_local_transport_parameters

fail() {
  echo "FAIL ($MODE, expect $EXPECT): $*" >&2
  exit 1
}

# Leave nothing for the next check on this device: neither the transfer parameter, nor a restored
# service_enabled, with which BootReceiver would start the overlay service when the app is next
# installed over.
cleanup() {
  timeout 30 "$ADB" shell settings delete secure "$TRANSFER_PARAM" > /dev/null 2>&1 || true
  timeout 30 "$ADB" shell pm clear "$PKG" > /dev/null 2>&1 || true
}
trap cleanup EXIT

# write_prefs <file> <body>: writes <body> as the app's own shared_prefs/<file>.
write_prefs() {
  printf "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n%s\n</map>\n" "$2" \
    | timeout 30 "$ADB" shell "run-as $PKG sh -c 'mkdir -p shared_prefs && cat > shared_prefs/$1'" \
    || fail "could not write $1 through run-as (is the debug build installed?)"
}

diagnostics() {
  echo "--- diagnostics"
  timeout 30 "$ADB" shell dumpsys package "$PKG" \
    | grep -iE "flags=|pkgFlags|stopped|versionName|targetSdk"
  timeout 30 "$ADB" shell dumpsys backup | head -60
  # "Agent error" covers a crash in the app, a backup agent that never connected, and one that timed
  # out. Only the log tells them apart.
  timeout 30 "$ADB" logcat -d -b main,system,crash -t 4000 \
    | grep -E 'Backup|PFTBT|LocalTransport|AndroidRuntime|ActivityManager|gb4pc' | tail -100
}

# run_adb <seconds> <adb argument>...: runs adb, leaves its output in ADB_OUT and returns its status.
# Fails the check, naming the command, when it does not finish in time.
run_adb() {
  local limit="$1" status=0
  shift
  ADB_OUT="$(timeout "$limit" "$ADB" "$@" 2>&1)" || status=$?
  if [[ $status -eq 124 ]]; then
    echo "$ADB_OUT"
    diagnostics >&2
    fail "'adb $*' did not finish within ${limit}s"
  fi
  return "$status"
}

# read_prefs <file>: leaves the file's contents in PREFS_TEXT, empty when the file is absent. Fails
# the check when the device does not say which: a lost read must not pass for an excluded file.
read_prefs() {
  local file="shared_prefs/$1"
  run_adb 30 shell "run-as $PKG sh -c 'if [ -e $file ]; then cat $file; fi; echo end-of-read'"
  PREFS_TEXT="${ADB_OUT//$'\r'/}"
  [[ "$PREFS_TEXT" == *end-of-read ]] || fail "could not read $1: $ADB_OUT"
  PREFS_TEXT="${PREFS_TEXT%end-of-read}"
}

# A package that was installed and never launched is in the stopped state, which the backup
# manager can refuse to back up; launch once, then seed without touching the app again.
#
# On its first start the app writes permission_history_seeded to its per-install file, from memory
# and in the background. Seeding before that write would lose the seeded values, so wait for it. The
# wait also fails if the app has come to keep that flag in some other file. Clearing the app first
# ends any process it already has, which would not write the flag again.
echo "=== Launching the app once"
run_adb 60 shell pm clear "$PKG"
[[ "$ADB_OUT" == *Success* ]] || fail "could not clear $PKG before the check (is it installed?)"
run_adb 60 shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 || true
launched=false
for _ in $(seq 30); do
  read_prefs "$INSTALL_PREFS"
  if [[ "$PREFS_TEXT" == *permission_history_seeded*"</map>"* ]]; then
    launched=true
    break
  fi
  sleep 2
done
if ! $launched; then
  diagnostics >&2
  fail "the app did not write permission_history_seeded to $INSTALL_PREFS after its launch (30 tries, 2s apart)"
fi

echo "=== Seeding both prefs files"
write_prefs "$PREFS" '    <string name="gallery_package">com.example.gallery</string>
    <string name="overlay_positions">backup-restore-check</string>
    <long name="camera_debounce_ms" value="123" />
    <boolean name="focusable_overlay" value="true" />'
write_prefs "$INSTALL_PREFS" '    <boolean name="service_enabled" value="true" />
    <boolean name="setup_completed" value="true" />
    <boolean name="permission_history_seeded" value="true" />
    <boolean name="runtime_permission_requested_android.permission.READ_MEDIA_IMAGES" value="true" />'
read_prefs "$INSTALL_PREFS"
[[ -n "$PREFS_TEXT" ]] || fail "$INSTALL_PREFS reads back empty after being written"

echo "=== Selecting the local transport ($MODE)"
run_adb 30 shell bmgr enable true
run_adb 30 shell bmgr transport "$TRANSPORT"
[[ "$ADB_OUT" == *"Selected transport $TRANSPORT"* ]] || fail "bmgr did not select $TRANSPORT: $ADB_OUT"
if [[ "$MODE" == device-transfer ]]; then
  run_adb 30 shell settings put secure "$TRANSFER_PARAM" 'is_device_transfer=true'
else
  run_adb 30 shell settings delete secure "$TRANSFER_PARAM"
fi
# Both sections exclude the same file, so a check in the wrong mode could pass unnoticed.
run_adb 30 shell settings get secure "$TRANSFER_PARAM"
actual_mode=cloud
[[ "$ADB_OUT" == *is_device_transfer=true* ]] && actual_mode=device-transfer
[[ "$actual_mode" == "$MODE" ]] || fail "the device is set for a $actual_mode backup: $ADB_OUT"

# An "Agent error" gets one more try: the backup never ran, so it says nothing about the rules, and
# one was seen on an API 35 emulator that passed on the next run. No other failure is retried.
for attempt in 1 2; do
  echo "=== Backing up (attempt $attempt)"
  run_adb 120 shell bmgr backupnow "$PKG"
  echo "$ADB_OUT"
  grep -q "Package $PKG with result: Success" <<< "$ADB_OUT" && break
  diagnostics >&2
  if [[ $attempt -eq 2 ]] || ! grep -q "Package $PKG with result: Agent error" <<< "$ADB_OUT"; then
    fail "bmgr backupnow did not report Success for $PKG"
  fi
done

echo "=== Clearing the app's data"
run_adb 60 shell pm clear "$PKG"
[[ "$ADB_OUT" == *Success* ]] || fail "pm clear did not report Success"
read_prefs "$PREFS"
[[ -z "$PREFS_TEXT" ]] || fail "$PREFS survived pm clear, so the restore proves nothing"

echo "=== Restoring"
# `bmgr restore <package>` is rejected on API 30 and 35 ("restore <token> <package>" is required),
# so list the transport's restore sets and try each token until the settings file reappears.
run_adb 30 shell bmgr list sets
echo "$ADB_OUT"
tokens="$(sed -n 's/^[[:space:]]*\([0-9a-fA-F][0-9a-fA-F]*\)[[:space:]]*:.*/\1/p' <<< "$ADB_OUT")"
[[ -n "$tokens" ]] || fail "bmgr list sets showed no restore set"

# bmgr prints "restoreFinished: 0" once a restore has completed without an error. Only then does a
# missing file mean that it was not in the backup.
restored=false
for token in $tokens; do
  echo "--- bmgr restore $token $PKG"
  run_adb 120 shell bmgr restore "$token" "$PKG"
  echo "$ADB_OUT"
  grep -qE '^restoreFinished: 0[[:space:]]*$' <<< "$ADB_OUT" || continue
  read_prefs "$PREFS"
  if [[ -n "$PREFS_TEXT" ]]; then
    restored=true
    break
  fi
done
if ! $restored; then
  diagnostics >&2
  fail "no restore set gave a finished restore that brought back $PREFS"
fi

echo "=== Restored files"
read_prefs "$PREFS"
restored_settings="$PREFS_TEXT"
read_prefs "$INSTALL_PREFS"
restored_install="$PREFS_TEXT"
echo "--- $PREFS"
echo "$restored_settings"
echo "--- $INSTALL_PREFS"
echo "${restored_install:-(absent)}"

grep -q 'com.example.gallery' <<< "$restored_settings" || fail "gallery_package did not come back"
grep -q 'name="camera_debounce_ms" value="123"' <<< "$restored_settings" \
  || fail "camera_debounce_ms did not come back"

if [[ "$EXPECT" == excluded ]]; then
  [[ -z "$restored_install" ]] || fail "$INSTALL_PREFS came back, but the rules exclude it"
else
  grep -q 'name="service_enabled" value="true"' <<< "$restored_install" \
    || fail "$INSTALL_PREFS did not come back, though this build's rules do not exclude it for $MODE"
fi
echo "PASS ($MODE, expect $EXPECT)"
