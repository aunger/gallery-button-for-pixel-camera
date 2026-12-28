#!/usr/bin/env bash
# test_backup_restore_check.sh: Shell-based tests for backup-restore-check.sh's backup step.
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

# The script sleeps while the real app starts; the fake one needs no wait.
mkdir "$WORK/bin"
printf '#!/bin/sh\n' > "$WORK/bin/sleep"

# $FAKE_DEVICE/prefs is the app's shared_prefs, and backup what was backed up.
cat > "$WORK/bin/adb" <<'EOF_ADB'
#!/usr/bin/env bash
cd "$FAKE_DEVICE" || exit 1
args="$*"
file="${args##*shared_prefs/}"
case "$args" in
  *"cat > shared_prefs/"*) cat > "prefs/${file%\'}" ;;
  *"cat shared_prefs/"*) cat "prefs/$file" ;;
  "shell bmgr transport "*) echo "Selected transport" ;;
  "shell bmgr backupnow "*)
    echo x >> backups
    result="$(sed -n "$(wc -l < backups)p" results)"
    if [[ "$result" == Success ]]; then
      cp prefs/* backup/
      [[ "$FAKE_RULES" == broken ]] || rm backup/gb4pc_install_prefs.xml
    fi
    echo "Package com.gb4pc with result: $result"
    echo "Backup finished with result: Success"
    ;;
  "shell pm clear "*) rm -f prefs/*; echo Success ;;
  "shell bmgr list sets") echo "  1 : Local disk image" ;;
  "shell bmgr restore "*) cp backup/* prefs/ ;;
  "logcat "*) echo "E BackupManagerService: the fake device's log" ;;
esac
EOF_ADB
chmod +x "$WORK/bin/adb" "$WORK/bin/sleep"

# run_check <rules> <result>...: runs the check on a fresh fake device whose
# backups end in each <result> in turn. Sets STATUS, OUTPUT and BACKUPS.
run_check() {
  export FAKE_RULES="$1"
  shift
  FAKE_DEVICE="$(mktemp -d "$WORK/device.XXXX")"
  export FAKE_DEVICE
  mkdir "$FAKE_DEVICE/prefs" "$FAKE_DEVICE/backup"
  printf '%s\n' "$@" > "$FAKE_DEVICE/results"
  STATUS=0
  OUTPUT="$(PATH="$WORK/bin:$PATH" bash "$CHECK" "$WORK/bin/adb" cloud excluded 2>&1)" || STATUS=$?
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
run_check working "Success" "Success"
expect 0 1 "PASS (cloud, expect excluded)" "passes after one backup"

echo "=== (b) One agent error is retried ==="
run_check working "Agent error" "Success"
expect 0 2 "PASS (cloud, expect excluded)" "passes after the second backup"
expect 0 2 "the fake device's log" "prints the device log of the failed one"

echo "=== (c) A second agent error fails the check ==="
run_check working "Agent error" "Agent error" "Success"
expect 1 2 "bmgr backupnow did not report Success" "fails after two backups"

echo "=== (d) Any other backup failure is not retried ==="
run_check working "Backup is not allowed" "Success"
expect 1 1 "bmgr backupnow did not report Success" "fails after one backup"

echo "=== (e) A retry does not hide a broken rule ==="
run_check broken "Agent error" "Success"
expect 1 2 "gb4pc_install_prefs.xml came back" "fails when the per-install file comes back"

echo ""
echo "Results: $PASS passed, $FAIL failed"
[[ "$FAIL" -eq 0 ]]
