#!/usr/bin/env bash
# test_install_plugins.sh: tests the wiring of .claude/install-plugins.sh, which
# fetches aunger/dot-and-tilde's install script at the commit .claude/gb4pc-tools
# pins and runs it on that marketplace and on .claude/gb4pc-ersatz. That script's own
# behaviour is tested in dot-and-tilde.
#
# No network: each case copies install-plugins.sh into a fixture checkout beside a
# fixture gb4pc-tools marketplace, whose url a git insteadOf rule maps to a local repository
# holding a fixture install script at two commits. GIT_ALLOW_PROTOCOL=file refuses
# every other URL, so a fetch from anywhere but the marketplace's url fails here.
#
# Always exits 0 on success, non-zero on failure.

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
INSTALL_SH="$REPO_ROOT/.claude/install-plugins.sh"
HOOK="$REPO_ROOT/.claude/hooks/session-start.sh"

PASS=0
FAIL=0
pass() { echo "  PASS: $1"; PASS=$((PASS + 1)); }
fail() { echo "  FAIL: $1"; FAIL=$((FAIL + 1)); }

TMP="$(mktemp -d "${TMPDIR:-/tmp}/install-plugins-test-XXXXXX")"
trap 'rm -rf "$TMP"' EXIT

# Isolates git from the user's and the system's configuration.
export GIT_CONFIG_NOSYSTEM=1
export GIT_CONFIG_GLOBAL="$TMP/gitconfig"
export GIT_ALLOW_PROTOCOL=file
export GIT_AUTHOR_NAME=test GIT_AUTHOR_EMAIL=test@example.invalid
export GIT_COMMITTER_NAME=test GIT_COMMITTER_EMAIL=test@example.invalid

# The upstream: a fixture install script that prints its name and arguments at the
# pinned commit, then a later commit whose script says so. The pinned one exits with
# FIXTURE_EXIT when its marketplace directory's name is FIXTURE_FAIL.
UPSTREAM="$TMP/upstream"
git init -q "$UPSTREAM"
mkdir -p "$UPSTREAM/.claude"
commit_script() {
    printf '%s\n' "$1" > "$UPSTREAM/.claude/install-plugins.sh"
    git -C "$UPSTREAM" add .claude/install-plugins.sh
    git -C "$UPSTREAM" commit -q -m "$2"
    git -C "$UPSTREAM" rev-parse HEAD
}
# shellcheck disable=SC2016
PINNED=$(commit_script 'echo "[fixture] pinned 0=$0 args=$*"; [[ "${1##*/}" != "${FIXTURE_FAIL:-}" ]] || exit "$FIXTURE_EXIT"' pinned)
# shellcheck disable=SC2016
commit_script 'echo "[fixture] later 0=$0 args=$*"' later > /dev/null
git -C "$UPSTREAM" config uploadpack.allowAnySHA1InWant true
git config --file "$GIT_CONFIG_GLOBAL" "url.file://$UPSTREAM.insteadOf" "https://github.com/fixture/upstream"

# make_case <dir> <sha>: a checkout holding install-plugins.sh and a marketplace whose
# first entry pins <sha> at the url fixture/upstream.
make_case() {
    local case_dir="$1" sha="$2"
    mkdir -p "$case_dir/repo/.claude/gb4pc-tools/.claude-plugin" "$case_dir/tmp"
    cp "$INSTALL_SH" "$case_dir/repo/.claude/install-plugins.sh"
    cat > "$case_dir/repo/.claude/gb4pc-tools/.claude-plugin/marketplace.json" << JSON
{"name": "fixture-tools", "plugins": [{"name": "alpha", "source": {"source": "git-subdir", "url": "fixture/upstream", "path": "plugins/alpha", "sha": "$sha"}}]}
JSON
}

# run_case <dir> [env assignments...]: runs the copy from / with TMPDIR in the case,
# as a person would from a terminal, without CLAUDE_PROJECT_DIR.
run_case() {
    local case_dir="$1"
    shift
    (cd / && env -u CLAUDE_PROJECT_DIR TMPDIR="$case_dir/tmp" "$@" \
        bash "$case_dir/repo/.claude/install-plugins.sh" > "$case_dir/stdout" 2> "$case_dir/stderr")
}

echo "=== (a) it runs the script at the commit the marketplace pins, from its url ==="
CASE_A="$TMP/a"
make_case "$CASE_A" "$PINNED"
if run_case "$CASE_A"; then
    pass "the run exits 0"
else
    fail "the run should exit 0; stderr: $(cat "$CASE_A/stderr")"
fi
# both_runs <case dir>: the stdout of a run that reaches both marketplaces.
both_runs() {
    printf '[fixture] pinned 0=install-plugins.sh args=%s\n' \
        "$1/repo/.claude/gb4pc-tools" "$1/repo/.claude/gb4pc-ersatz"
}
expected=$(both_runs "$CASE_A")
if [[ "$(cat "$CASE_A/stdout")" == "$expected" ]]; then
    pass "stdout is the pinned script's line for gb4pc-tools, then for gb4pc-ersatz, each beside install-plugins.sh"
else
    fail "stdout should be '$expected', got: $(cat "$CASE_A/stdout")"
fi
if [[ -z "$(ls -A "$CASE_A/tmp")" ]]; then
    pass "the temporary repository is removed"
else
    fail "the temporary repository was left in TMPDIR: $(ls -A "$CASE_A/tmp")"
fi

echo ""
echo "=== (b) a failure on either marketplace is the run's, and does not stop the other ==="
CASE_B="$TMP/b"
make_case "$CASE_B" "$PINNED"
for failing in gb4pc-tools gb4pc-ersatz; do
    run_case "$CASE_B" FIXTURE_FAIL="$failing" FIXTURE_EXIT=3
    status=$?
    if [[ "$status" -eq 3 && "$(cat "$CASE_B/stdout")" == "$(both_runs "$CASE_B")" ]]; then
        pass "exit 3 from the fetched script on $failing is the run's exit 3, and both marketplaces are run"
    else
        fail "with $failing failing, the run should exit 3 after running both, got $status and: $(cat "$CASE_B/stdout")"
    fi
done

echo ""
echo "=== (c) a pin the url does not have fails the run, and runs nothing ==="
CASE_C="$TMP/c"
make_case "$CASE_C" "0000000000000000000000000000000000000000"
if run_case "$CASE_C"; then
    fail "the run should fail when the pinned commit cannot be fetched"
else
    pass "the run fails"
fi
if [[ -s "$CASE_C/stdout" ]]; then
    fail "that run should print nothing on stdout, got: $(cat "$CASE_C/stdout")"
else
    pass "that run prints nothing on stdout"
fi

echo ""
echo "=== (d) the session-start hook calls it and catches its failure ==="
if python3 - "$HOOK" << 'PY'
import re
import sys

with open(sys.argv[1], encoding="utf-8") as handle:
    lines = [line for line in handle if not line.lstrip().startswith("#")]
text = "".join(lines)
guard = text.find("CLAUDE_CODE_REMOTE")
call = re.search(r'\.\./install-plugins\.sh"\s*\\\n\s*\|\||\.\./install-plugins\.sh"\s*\|\|', text)
android = text.find("$SDKMANAGER\" --licenses")
sys.exit(0 if guard != -1 and call and guard < call.start() < android else 1)
PY
then
    pass "the hook runs install-plugins.sh after its CLAUDE_CODE_REMOTE guard, with ||, before the Android setup"
else
    fail "the hook should run .claude/install-plugins.sh after its CLAUDE_CODE_REMOTE guard and before the Android setup, followed by || so a failure is reported instead of ending the hook"
fi

# ── Summary ──────────────────────────────────────────────────────────────────
echo ""
echo "test_install_plugins.sh: $PASS passed, $FAIL failed"
[[ "$FAIL" -eq 0 ]] && exit 0
exit 1
