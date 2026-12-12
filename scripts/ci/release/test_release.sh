#!/usr/bin/env bash
# test_release.sh: Shell-based tests for release.sh.
#
# `gh` is replaced on PATH by a fake that logs each call's method, endpoint and
# fields to $FAKE_DIR/calls and answers from fixture files in $FAKE_DIR:
#   releases.json   the release list (a JSON array); absent means no releases
#   ref.json        the tag's ref; absent means the tag does not exist (404)
#   tagobj.json     the annotated tag object a ref of type "tag" points to
#   fail_<name>     makes the call named <name> fail: refs, status_success,
#                   status_failure, list
#
# Covers:
#   check
#   (a) No release, no tag -> published=false, tag_exists=false
#   (b) Published release with the APK -> published=true, the tag is not read
#   (c) Published release without the APK -> fails, naming the tag
#   (d) Tag on the dispatched commit -> tag_exists=true
#   (e) Tag on another commit, lightweight or annotated -> fails
#   (f) An existing draft does not count as published
#   (g) A tag name that is not "v" and a semver version -> fails before any
#       call, naming the rule; semver tags, prerelease and build too, pass
#   (h) A ref read failing other than with 404 -> fails
#   tag
#   (i) Gate success, then the tag, then gate failure, in that order
#   (j) Tag creation failing -> the gate is still reset, and the step fails
#   (k) A failed reset fails the step even when the tag was created
#   draft
#   (l) No release -> a draft with generated notes, then the APK uploaded
#   (m) A draft with notes -> the notes are kept, the earlier APK replaced
#   (n) A draft with blank notes -> generated notes are set
#   (o) A release published since check -> fails, nothing uploaded
#   (p) No call sets prerelease or make_latest
#
# Always exits 0 on success, non-zero on failure.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RELEASE="$SCRIPT_DIR/release.sh"

PASS=0
FAIL=0

pass() { echo "  PASS: $1"; PASS=$((PASS + 1)); }
fail() { echo "  FAIL: $1"; FAIL=$((FAIL + 1)); }
expect_eq() {
  if [[ "$2" == "$3" ]]; then pass "$1"; else fail "$1: expected '$2', got '$3'"; fi
}
expect_contains() {
  if [[ "$3" == *"$2"* ]]; then pass "$1"; else fail "$1: expected '$2' in '$3'"; fi
}
expect_lacks() {
  if [[ "$3" != *"$2"* ]]; then pass "$1"; else fail "$1: did not expect '$2' in '$3'"; fi
}

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

BIN="$TMP/bin"
mkdir -p "$BIN"
cat > "$BIN/gh" <<'EOF'
#!/usr/bin/env bash
# Fake gh: only `gh api`, as release.sh calls it.
[[ "$1" == "api" ]] || { echo "fake gh: unexpected $*" >&2; exit 99; }
shift
method=GET endpoint="" fields=() input=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    -X) method="$2"; shift 2 ;;
    -f|-F) fields+=("$2"); shift 2 ;;
    -H) shift 2 ;;
    --input) input="$2"; shift 2 ;;
    --paginate) shift ;;
    -*) echo "fake gh: unexpected option $1" >&2; exit 99 ;;
    *) endpoint="$1"; shift ;;
  esac
done
{
  printf '%s %s' "$method" "$endpoint"
  [[ ${#fields[@]} -eq 0 ]] || printf ' %s' "${fields[@]}"
  echo
} >> "$FAKE_DIR/calls"
has_field() { [[ " ${fields[*]} " == *" $1 "* ]]; }
fails() { [[ -e "$FAKE_DIR/fail_$1" ]] && { echo "gh: Server Error (HTTP 500)" >&2; exit 1; }; return 0; }
case "$method $endpoint" in
  "GET repos/o/r/releases")
    fails list
    cat "$FAKE_DIR/releases.json" 2>/dev/null || echo '[]' ;;
  "GET repos/o/r/git/ref/tags/"*)
    fails ref
    [[ -e "$FAKE_DIR/ref.json" ]] || { echo '{"message":"Not Found"}'; echo "gh: Not Found (HTTP 404)" >&2; exit 1; }
    cat "$FAKE_DIR/ref.json" ;;
  "GET repos/o/r/git/tags/"*) cat "$FAKE_DIR/tagobj.json" ;;
  "POST repos/o/r/statuses/"*)
    if has_field state=success; then fails status_success; else fails status_failure; fi
    echo '{}' ;;
  "POST repos/o/r/git/refs") fails refs; echo '{}' ;;
  "POST repos/o/r/releases")
    echo '{"id":7,"draft":true,"body":"","assets":[],"upload_url":"https://uploads.example/repos/o/r/releases/7/assets{?name,label}"}' ;;
  "PATCH repos/o/r/releases/"*)
    jq -c '.[0]' "$FAKE_DIR/releases.json" ;;
  "POST repos/o/r/releases/generate-notes") echo '{"name":"n","body":"generated notes"}' ;;
  "DELETE repos/o/r/releases/assets/"*) ;;
  "POST https://uploads.example/"*) [[ -f "$input" ]] || exit 98; echo '{}' ;;
  *) echo "fake gh: unexpected call $method $endpoint" >&2; exit 99 ;;
esac
EOF
chmod +x "$BIN/gh"
export PATH="$BIN:$PATH" FAKE_DIR="$TMP/fake"

SHA=1111111111111111111111111111111111111111
OTHER=2222222222222222222222222222222222222222
APK_DIR="$TMP/apk"
mkdir -p "$APK_DIR"
APK="$APK_DIR/gb4pc-1.2.3.apk"
echo apk > "$APK"

# release_json DRAFT BODY ASSET...: one release for v1.2.3 with the named assets.
release_json() {
  local draft="$1" body="$2"
  shift 2
  jq -cn --argjson draft "$draft" --arg body "$body" --args \
    '[{id: 5, tag_name: "v1.2.3", draft: $draft, body: $body,
       upload_url: "https://uploads.example/repos/o/r/releases/5/assets{?name,label}",
       assets: [$ARGS.positional | to_entries[] | {id: (100 + .key), name: .value}]}]' "$@"
}

# run SUBCOMMAND ARG3 [ARG4]: runs release.sh against repo o/r and sets RC,
# OUT (stdout and stderr), OUTPUTS ($GITHUB_OUTPUT) and CALLS (the gh log).
# Fixtures are written into $FAKE_DIR by the caller after `reset`.
reset() { rm -rf "$FAKE_DIR"; mkdir -p "$FAKE_DIR"; }
run() {
  : > "$FAKE_DIR/calls"
  : > "$FAKE_DIR/output"
  RC=0
  OUT="$(GITHUB_OUTPUT="$FAKE_DIR/output" "$RELEASE" "$1" o/r "$2" "$3" 2>&1)" || RC=$?
  OUTPUTS="$(cat "$FAKE_DIR/output")"
  CALLS="$(cat "$FAKE_DIR/calls")"
}

echo "check"

reset
run check v1.2.3 "$SHA"
expect_eq "(a) exit status" 0 "$RC"
expect_eq "(a) outputs" $'version=1.2.3\npublished=false\ntag_exists=false' "$OUTPUTS"

reset
release_json false notes gb4pc-1.2.3.apk > "$FAKE_DIR/releases.json"
echo "{\"object\":{\"type\":\"commit\",\"sha\":\"$OTHER\"}}" > "$FAKE_DIR/ref.json"
run check v1.2.3 "$SHA"
expect_eq "(b) exit status" 0 "$RC"
expect_eq "(b) outputs" $'version=1.2.3\npublished=true' "$OUTPUTS"
expect_lacks "(b) the tag is not read" "git/ref" "$CALLS"

reset
release_json false notes other.apk > "$FAKE_DIR/releases.json"
run check v1.2.3 "$SHA"
expect_eq "(c) exit status" 1 "$RC"
expect_contains "(c) the error names the tag" "::error::Release v1.2.3 is already published without gb4pc-1.2.3.apk" "$OUT"

reset
echo "{\"object\":{\"type\":\"commit\",\"sha\":\"$SHA\"}}" > "$FAKE_DIR/ref.json"
run check v1.2.3 "$SHA"
expect_eq "(d) exit status" 0 "$RC"
expect_eq "(d) outputs" $'version=1.2.3\npublished=false\ntag_exists=true' "$OUTPUTS"

reset
echo "{\"object\":{\"type\":\"commit\",\"sha\":\"$OTHER\"}}" > "$FAKE_DIR/ref.json"
run check v1.2.3 "$SHA"
expect_eq "(e) lightweight: exit status" 1 "$RC"
expect_contains "(e) lightweight: error" "::error::Tag v1.2.3 points to $OTHER" "$OUT"

reset
echo '{"object":{"type":"tag","sha":"3333"}}' > "$FAKE_DIR/ref.json"
echo "{\"object\":{\"type\":\"commit\",\"sha\":\"$OTHER\"}}" > "$FAKE_DIR/tagobj.json"
run check v1.2.3 "$SHA"
expect_eq "(e) annotated: exit status" 1 "$RC"
expect_contains "(e) annotated: error" "::error::Tag v1.2.3 points to $OTHER" "$OUT"
echo "{\"object\":{\"type\":\"commit\",\"sha\":\"$SHA\"}}" > "$FAKE_DIR/tagobj.json"
run check v1.2.3 "$SHA"
expect_eq "(e) annotated on the commit: exit status" 0 "$RC"

reset
release_json true "" gb4pc-1.2.3.apk > "$FAKE_DIR/releases.json"
run check v1.2.3 "$SHA"
expect_eq "(f) exit status" 0 "$RC"
expect_eq "(f) outputs" $'version=1.2.3\npublished=false\ntag_exists=false' "$OUTPUTS"

for bad in 1.2.3 "v1.2.3/x" "v1.2 3" "v" "v.1" V0.0.17 0.0.17 v1.2 v01.2.3 v1.2.3-01 \
  vbeta "v1..2" v1.2.3- v1.2.3+ "v1.2.3-rc..1" "v1.2.3_1" " v1.2.3" "v1.2.3 "; do
  reset
  run check "$bad" "$SHA"
  expect_eq "(g) '$bad': exit status" 1 "$RC"
  expect_eq "(g) '$bad': no call" "" "$CALLS"
  expect_contains "(g) '$bad': error" \
    "::error::Tag '$bad' is not a lowercase 'v' followed by a Semantic Versioning 2.0.0 version" "$OUT"
done
for good in v0.0.17 v0.0.16-alpha.3 v1.2.3-rc.1+build.5 v10.20.30 v1.0.0-0.3.7 v1.0.0-x-y.0a+001; do
  reset
  run check "$good" "$SHA"
  expect_eq "(g) '$good': exit status" 0 "$RC"
  expect_contains "(g) '$good': version" "version=${good#v}" "$OUTPUTS"
done

reset
touch "$FAKE_DIR/fail_ref"
run check v1.2.3 "$SHA"
expect_eq "(h) exit status" 1 "$RC"
expect_contains "(h) error" "::error::Could not read tag v1.2.3." "$OUT"

echo "tag"

reset
run tag v1.2.3 "$SHA"
expect_eq "(i) exit status" 0 "$RC"
expect_eq "(i) calls in order" \
  "POST repos/o/r/statuses/$SHA state=success context=release-gate description=The Release workflow is creating v1.2.3
POST repos/o/r/git/refs ref=refs/tags/v1.2.3 sha=$SHA
POST repos/o/r/statuses/$SHA state=failure context=release-gate description=v[0-9]* tags are created only by the Release workflow" \
  "$CALLS"

reset
touch "$FAKE_DIR/fail_refs"
run tag v1.2.3 "$SHA"
expect_eq "(j) exit status" 1 "$RC"
expect_contains "(j) the gate is reset" "POST repos/o/r/statuses/$SHA state=failure" "$CALLS"

reset
touch "$FAKE_DIR/fail_status_failure"
run tag v1.2.3 "$SHA"
expect_eq "(k) exit status" 1 "$RC"
expect_contains "(k) the tag was created" "POST repos/o/r/git/refs" "$CALLS"
expect_contains "(k) error" "::error::Could not reset release-gate on $SHA" "$OUT"

echo "draft"

reset
run draft v1.2.3 "$APK"
expect_eq "(l) exit status" 0 "$RC"
expect_eq "(l) calls" \
  "GET repos/o/r/releases
POST repos/o/r/releases tag_name=v1.2.3 name=GB4PC v1.2.3 draft=true generate_release_notes=true
POST https://uploads.example/repos/o/r/releases/7/assets?name=gb4pc-1.2.3.apk" \
  "$CALLS"
ALL_CALLS="$CALLS"

reset
release_json true "maintainer notes" other.apk gb4pc-1.2.3.apk > "$FAKE_DIR/releases.json"
run draft v1.2.3 "$APK"
expect_eq "(m) exit status" 0 "$RC"
expect_eq "(m) calls" \
  "GET repos/o/r/releases
PATCH repos/o/r/releases/5 name=GB4PC v1.2.3
DELETE repos/o/r/releases/assets/101
POST https://uploads.example/repos/o/r/releases/5/assets?name=gb4pc-1.2.3.apk" \
  "$CALLS"
ALL_CALLS+="$CALLS"

reset
release_json true $' \n\t' > "$FAKE_DIR/releases.json"
run draft v1.2.3 "$APK"
expect_eq "(n) exit status" 0 "$RC"
expect_eq "(n) calls" \
  "GET repos/o/r/releases
POST repos/o/r/releases/generate-notes tag_name=v1.2.3
PATCH repos/o/r/releases/5 name=GB4PC v1.2.3 body=generated notes
POST https://uploads.example/repos/o/r/releases/5/assets?name=gb4pc-1.2.3.apk" \
  "$CALLS"
ALL_CALLS+="$CALLS"

reset
release_json false "" > "$FAKE_DIR/releases.json"
run draft v1.2.3 "$APK"
expect_eq "(o) exit status" 1 "$RC"
expect_eq "(o) only the list is read" "GET repos/o/r/releases" "$CALLS"

expect_lacks "(p) no prerelease" "prerelease" "$ALL_CALLS"
expect_lacks "(p) no make_latest" "make_latest" "$ALL_CALLS"

echo
echo "Passed: $PASS, failed: $FAIL"
[[ "$FAIL" -eq 0 ]]
