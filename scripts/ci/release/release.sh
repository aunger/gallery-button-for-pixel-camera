#!/usr/bin/env bash
# release.sh: the GitHub API steps of .github/workflows/release.yml (issue #1461).
#
# Usage:
#   release.sh check REPO TAG SHA   decide what the run does; writes version,
#                                   published and tag_exists to $GITHUB_OUTPUT
#   release.sh tag   REPO TAG SHA   create TAG on SHA while release-gate is success
#   release.sh draft REPO TAG APK   create or update TAG's draft, attaching APK
#
# Only `gh api` is used: the get-release-by-tag endpoint does not return drafts,
# so releases are listed instead. Tested by test_release.sh.

set -euo pipefail

GATE_CONTEXT="release-gate"
APK_TYPE="application/vnd.android.package-archive"

die() {
  echo "::error::$*" >&2
  exit 1
}

output() {
  echo "$1=$2" >> "${GITHUB_OUTPUT:-/dev/stdout}"
}

# Release tags are "v" and a Semantic Versioning 2.0.0 version, such as v0.0.17
# or v0.0.17-rc.1. This is semver.org's suggested regex in POSIX ERE. The tag
# ruleset's target, v[0-9]*, is looser because its fnmatch cannot express
# semver, so this is where the rule is enforced; it also keeps the tag, which is
# interpolated into API paths, a plain name.
SEMVER_ID='(0|[1-9][0-9]*|[0-9]*[a-zA-Z-][0-9a-zA-Z-]*)'
SEMVER_TAG="^v(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)(-$SEMVER_ID(\\.$SEMVER_ID)*)?(\\+[0-9a-zA-Z-]+(\\.[0-9a-zA-Z-]+)*)?\$"

check_tag_name() {
  [[ "$1" =~ $SEMVER_TAG ]] ||
    die "Tag '$1' is not a lowercase 'v' followed by a Semantic Versioning 2.0.0 version, such as v0.0.17 or v0.0.17-rc.1."
}

# find_release REPO TAG: prints TAG's release (draft or published) as one line
# of JSON, or nothing if there is none.
find_release() {
  gh api --paginate "repos/$1/releases" |
    jq -c --arg tag "$2" '.[] | select(.tag_name == $tag)' | head -n 1
}

# tag_commit REPO TAG: prints the commit TAG points to, or nothing if TAG does
# not exist. An annotated tag is followed to its commit.
tag_commit() {
  local err ref type sha
  err="$(mktemp)"
  if ! ref="$(gh api "repos/$1/git/ref/tags/$2" 2>"$err")"; then
    if grep -q "HTTP 404" "$err"; then
      rm -f "$err"
      return 0
    fi
    cat "$err" >&2
    rm -f "$err"
    die "Could not read tag $2."
  fi
  rm -f "$err"
  type="$(jq -r '.object.type' <<<"$ref")"
  sha="$(jq -r '.object.sha' <<<"$ref")"
  while [[ "$type" == "tag" ]]; do
    ref="$(gh api "repos/$1/git/tags/$sha")"
    type="$(jq -r '.object.type' <<<"$ref")"
    sha="$(jq -r '.object.sha' <<<"$ref")"
  done
  echo "$sha"
}

cmd_check() {
  local repo="$1" tag="$2" sha="$3" version apk release commit
  check_tag_name "$tag"
  version="${tag#v}"
  apk="gb4pc-$version.apk"
  output version "$version"

  release="$(find_release "$repo" "$tag")"
  if [[ -n "$release" && "$(jq -r '.draft' <<<"$release")" == "false" ]]; then
    if jq -e --arg apk "$apk" 'any(.assets[]; .name == $apk)' <<<"$release" >/dev/null; then
      echo "Release $tag is already published with $apk; nothing to do."
      output published true
      return 0
    fi
    die "Release $tag is already published without $apk. A published release cannot take the APK; see .github/workflows/CLAUDE.md."
  fi
  output published false

  commit="$(tag_commit "$repo" "$tag")"
  if [[ -n "$commit" && "$commit" != "$sha" ]]; then
    die "Tag $tag points to $commit, not to the dispatched commit $sha."
  fi
  output tag_exists "$([[ -n "$commit" ]] && echo true || echo false)"
}

set_gate() {
  gh api -X POST "repos/$1/statuses/$2" \
    -f state="$3" -f context="$GATE_CONTEXT" -f description="$4" >/dev/null
}

reset_gate() {
  set_gate "$GATE_REPO" "$GATE_SHA" failure "v[0-9]* tags are created only by the Release workflow" ||
    die "Could not reset $GATE_CONTEXT on $GATE_SHA; set it to failure by hand."
}

cmd_tag() {
  local repo="$1" tag="$2" sha="$3"
  check_tag_name "$tag"
  # Globals, because the EXIT trap runs after this function's locals are gone.
  GATE_REPO="$repo"
  GATE_SHA="$sha"
  # The reset is armed before the status is set, so it runs however this ends.
  # A failed reset fails the step: it would leave tag creation open.
  trap reset_gate EXIT
  set_gate "$repo" "$sha" success "The Release workflow is creating $tag"
  gh api -X POST "repos/$repo/git/refs" -f ref="refs/tags/$tag" -f sha="$sha" >/dev/null
  echo "Created tag $tag on $sha."
}

cmd_draft() {
  local repo="$1" tag="$2" apk_path="$3" apk release id upload_url notes
  local -a fields
  check_tag_name "$tag"
  [[ -f "$apk_path" ]] || die "APK $apk_path does not exist."
  apk="$(basename "$apk_path")"
  fields=(-f name="GB4PC $tag")

  release="$(find_release "$repo" "$tag")"
  if [[ -z "$release" ]]; then
    release="$(gh api -X POST "repos/$repo/releases" -f tag_name="$tag" "${fields[@]}" \
      -F draft=true -F generate_release_notes=true)"
    echo "Created draft release $tag."
  elif [[ "$(jq -r '.draft' <<<"$release")" != "true" ]]; then
    die "Release $tag was published during this run; its APK cannot be attached."
  else
    if ! jq -e '(.body // "") | test("\\S")' <<<"$release" >/dev/null; then
      notes="$(gh api -X POST "repos/$repo/releases/generate-notes" -f tag_name="$tag" |
        jq -r '.body')"
      fields+=(-f body="$notes")
    fi
    release="$(gh api -X PATCH "repos/$repo/releases/$(jq -r '.id' <<<"$release")" "${fields[@]}")"
    echo "Updated draft release $tag."
  fi

  id="$(jq -r '.id' <<<"$release")"
  while read -r asset_id; do
    gh api -X DELETE "repos/$repo/releases/assets/$asset_id" >/dev/null
    echo "Deleted the draft's earlier $apk."
  done < <(jq -r --arg apk "$apk" '.assets[] | select(.name == $apk) | .id' <<<"$release")

  # upload_url is a URI template ending in "{?name,label}".
  upload_url="$(jq -r '.upload_url' <<<"$release")"
  gh api -X POST "${upload_url%%\{*}?name=$apk" -H "Content-Type: $APK_TYPE" \
    --input "$apk_path" >/dev/null
  echo "Attached $apk to draft release $tag (id $id)."
}

usage() {
  echo "Usage: $0 {check REPO TAG SHA | tag REPO TAG SHA | draft REPO TAG APK}" >&2
  exit 2
}

[[ $# -eq 4 ]] || usage
case "$1" in
  check) cmd_check "$2" "$3" "$4" ;;
  tag) cmd_tag "$2" "$3" "$4" ;;
  draft) cmd_draft "$2" "$3" "$4" ;;
  *) usage ;;
esac
