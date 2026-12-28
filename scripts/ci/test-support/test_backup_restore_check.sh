#!/usr/bin/env bash
# test_backup_restore_check.sh: Shell-based tests for backup-restore-check.sh.
#
# Drives the script against a fake adb that keeps the app's prefs files in a
# directory and answers each `bmgr backupnow` with the next result the test
# lists.
#
# Covers:
#   (a) A backup that succeeds at once is not repeated
#   (b) One "Agent error" is retried, with the device log printed
#   (c) A second "Agent error" fails the check, without a third try
#   (d) Any other backup failure fails the check at once
#   (e) A retry does not hide a rule that lets the per-install file through
#   (f) A backup that hangs is named, with the device log, and not retried
#   (g) A restore that hangs is named
#   (h) An app that does not write its per-install file is reported before
#       anything is backed up
#   (i) A read that fails after the restore is not taken for an excluded file
#   (j) A process and files left by an earlier check do not affect this one,
#       and this one leaves neither behind
#   (k) A restore that ends in an error fails the check, whatever it restored
#   (l) A device-transfer check fails when the device does not take the setting
#       that makes it one, and passes when it does
#
# Always exits 0 on success, non-zero on failure.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHECK="${CHECK:-$SCRIPT_DIR/backup-restore-check.sh}"

PASS=0
FAIL=0

pass() { echo "  PASS: $1"; PASS=$((PASS + 1)); }
fail() { echo "  FAIL: $1"; FAIL=$((FAIL + 1)); }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# The script polls the device and gives each adb call a time limit. The fake
# device needs no pause between polls, and one second is enough for any call.
mkdir "$WORK/bin"
printf '#!/bin/sh\n' > "$WORK/bin/sleep"
REAL_TIMEOUT="$(command -v timeout)"
REAL_SLEEP="$(command -v sleep)"
export REAL_TIMEOUT REAL_SLEEP
cat > "$WORK/bin/timeout" <<'EOF_TIMEOUT'
#!/usr/bin/env bash
shift
exec "$REAL_TIMEOUT" 1 "$@"
EOF_TIMEOUT

# $FAKE_DEVICE/prefs is the app's shared_prefs, and backup what was backed up.
cat > "$WORK/bin/adb" <<'EOF_ADB'
#!/usr/bin/env bash
cd "$FAKE_DEVICE" || exit 1
args="$*"
file="${args#*shared_prefs/}"
file="${file%%[ \']*}"
case "$args" in
  *"if [ -e shared_prefs/"*)
    [[ "$FAKE_FAULT" == lost-read && -e restored && "$file" == gb4pc_install_prefs.xml ]] && exit 1
    if [ -e "prefs/$file" ]; then cat "prefs/$file"; fi
    echo end-of-read
    ;;
  *"cat > shared_prefs/"*)
    file="${args##*shared_prefs/}"
    cat > "prefs/${file%\'}"
    ;;
  "shell monkey "*)
    # Like the app, write the flag only as a new process starts.
    [[ "$FAKE_FAULT" == no-app-write || -e running ]] \
      || echo '<map><boolean name="permission_history_seeded" value="true" /></map>' \
        > prefs/gb4pc_install_prefs.xml
    touch running
    ;;
  *"cat > shared_prefs/"*) cat > "prefs/${file%\'}" ;;
  *"cat shared_prefs/"*) cat "prefs/$file" ;;
  "shell bmgr transport "*) echo "Selected transport $4 (formerly another)" ;;
  "shell bmgr backupnow "*)
    echo x >> backups
    [[ "$FAKE_FAULT" == hung-backup ]] && exec "$REAL_SLEEP" 20
    result="$(sed -n "$(wc -l < backups)p" results)"
    if [[ "$result" == Success ]]; then
      cp prefs/* backup/
      [[ "$FAKE_FAULT" == broken-rule || "$FAKE_FAULT" == partial-restore ]] \
        || rm backup/gb4pc_install_prefs.xml
    fi
    echo "Package com.gb4pc with result: $result"
    echo "Backup finished with result: Success"
    ;;
  "shell pm clear "*) rm -f prefs/* running; echo Success ;;
  "shell bmgr list sets") echo "  1 : Local disk image" ;;
  "shell bmgr restore "*)
    [[ "$FAKE_FAULT" == hung-restore ]] && exec "$REAL_SLEEP" 20
    cp backup/* prefs/
    touch restored
    if [[ "$FAKE_FAULT" == partial-restore ]]; then
      rm prefs/gb4pc_install_prefs.xml
      echo "restoreFinished: -1000"
    else
      echo "restoreFinished: 0"
    fi
    echo done
    ;;
  "shell settings put "*)
    [[ "$FAKE_FAULT" == lost-setting ]] || echo "$6" > setting
    ;;
  "shell settings delete "*) rm -f setting ;;
  "shell settings get "*) cat setting 2> /dev/null || echo null ;;
  "logcat "*) echo "E BackupManagerService: the fake device's log" ;;
esac
EOF_ADB
chmod +x "$WORK/bin/"*

# run_check <fault> <result>...: runs the check on a fresh fake device with
# <fault> (or none), whose backups end in each <result> in turn. Sets STATUS,
# OUTPUT and BACKUPS. MODE, when set, is the check's <mode> in place of cloud.
run_check() {
  export FAKE_FAULT="$1"
  shift
  FAKE_DEVICE="$(mktemp -d "$WORK/device.XXXX")"
  export FAKE_DEVICE
  mkdir "$FAKE_DEVICE/prefs" "$FAKE_DEVICE/backup"
  printf '%s\n' "$@" > "$FAKE_DEVICE/results"
  : > "$FAKE_DEVICE/backups"
  if [[ "$FAKE_FAULT" == leftovers ]]; then
    touch "$FAKE_DEVICE/running"
    echo '<map><boolean name="service_enabled" value="true" /></map>' \
      > "$FAKE_DEVICE/prefs/gb4pc_install_prefs.xml"
  fi
  STATUS=0
  OUTPUT="$(PATH="$WORK/bin:$PATH" bash "$CHECK" "$WORK/bin/adb" "${MODE:-cloud}" excluded 2>&1)" || STATUS=$?
  BACKUPS="$(wc -l < "$FAKE_DEVICE/backups")"
}

# expect <status> <backups> <text> <what>: checks run_check's outcome.
expect() {
  if [[ "$STATUS" -eq "$1" && "$BACKUPS" -eq "$2" && "$OUTPUT" == *"$3"* ]]; then
    pass "$4"
  else
    fail "$4: exited $STATUS after $BACKUPS backup(s), expected $1 after $2 and '$3' in: $OUTPUT"
  fi
}

echo "=== (a) A backup that succeeds at once is not repeated ==="
run_check none "Success" "Success"
expect 0 1 "PASS (cloud, expect excluded)" "passes after one backup"

echo "=== (b) One agent error is retried ==="
run_check none "Agent error" "Success"
expect 0 2 "PASS (cloud, expect excluded)" "passes after the second backup"
expect 0 2 "the fake device's log" "prints the device log of the failed one"

echo "=== (c) A second agent error fails the check ==="
run_check none "Agent error" "Agent error" "Success"
expect 1 2 "bmgr backupnow did not report Success" "fails after two backups"

echo "=== (d) Any other backup failure is not retried ==="
run_check none "Backup is not allowed" "Success"
expect 1 1 "bmgr backupnow did not report Success" "fails after one backup"

echo "=== (e) A retry does not hide a broken rule ==="
run_check broken-rule "Agent error" "Success"
expect 1 2 "gb4pc_install_prefs.xml came back" "fails when the per-install file comes back"

echo "=== (f) A hung backup is named, and not retried ==="
run_check hung-backup "Success"
expect 1 1 "'adb shell bmgr backupnow com.gb4pc' did not finish" "names the backup"
expect 1 1 "the fake device's log" "prints the device log"

echo "=== (g) A hung restore is named ==="
run_check hung-restore "Success"
expect 1 1 "'adb shell bmgr restore 1 com.gb4pc' did not finish" "names the restore"

echo "=== (h) An app that does not write its per-install file is reported ==="
run_check no-app-write "Success"
expect 1 0 "the app did not write permission_history_seeded" "fails before any backup"

echo "=== (i) A lost read is not taken for an excluded file ==="
run_check lost-read "Success"
expect 1 1 "could not read gb4pc_install_prefs.xml" "fails when the read does"

echo "=== (j) Nothing carries over from one check to the next ==="
run_check leftovers "Success"
expect 0 1 "PASS (cloud, expect excluded)" "passes with an old process and file"
if [[ -z "$(ls "$FAKE_DEVICE/prefs")" && ! -e "$FAKE_DEVICE/running" ]]; then
  pass "leaves no files and no process"
else
  fail "left $(ls "$FAKE_DEVICE/prefs" "$FAKE_DEVICE"/running 2>&1)"
fi

echo "=== (k) A restore that ends in an error fails the check ==="
run_check partial-restore "Success"
expect 1 1 "no restore set gave a finished restore" "fails although the file is absent"

echo "=== (l) A device-transfer check needs its setting ==="
MODE=device-transfer run_check lost-setting "Success"
expect 1 0 "the device is set for a cloud backup" "fails without the setting"
MODE=device-transfer run_check none "Success"
expect 0 1 "PASS (device-transfer, expect excluded)" "passes with it"

echo ""
echo "Results: $PASS passed, $FAIL failed"
[[ "$FAIL" -eq 0 ]]
