#!/usr/bin/env bash
# .claude/install-plugins.sh: install the plugins .claude/gb4pc-tools and
# .claude/gb4pc-ersatz list, at local scope for this checkout, or move them to the
# commit each marketplace pins.
#
# This repository keeps none of the install logic. These lines fetch aunger/dot-and-tilde's
# own .claude/install-plugins.sh at the commit .claude/gb4pc-tools pins, and run it once
# for each marketplace directory. They are the lines of "Installing from a
# `SessionStart` hook" in the orchestrate plugin's README, except that the marketplaces
# are found beside this file rather than through $CLAUDE_PROJECT_DIR, so a person can run
# it by hand without setting that, and that there are two: dot-and-tilde's script refuses
# a marketplace that pins more than one repository, and ersatz is in aunger/ersatz. See
# the comment at the top of dot-and-tilde's script for what it does and prints: stdout is
# one line per marketplace, which the hook passes into the session's context.
#
# The session-start hook's Step 0a runs it in cloud sessions; anywhere else, or to retry,
# run it by hand. Every run fetches the pinned commit from github.com, with git, because
# a cloud environment may allow only github.com. scripts/test_install_plugins.sh checks
# this wiring.
#
# Exit status: 0 when both runs of dot-and-tilde's script succeed, otherwise the last
# failing run's, since a failed run does not stop the next; or non-zero with nothing
# installed when gb4pc-tools cannot be read or the fetch fails.

set -euo pipefail

claude_dir="$(dirname "${BASH_SOURCE[0]}")"
script=$(
    tmp=$(mktemp -d) && trap 'rm -rf "$tmp"' EXIT &&
    read -r url sha < <(python3 -c 'import json, sys; s = json.load(open(sys.argv[1]))["plugins"][0]["source"]; print(s["url"], s["sha"])' "$claude_dir/gb4pc-tools/.claude-plugin/marketplace.json") &&
    git init -q --bare "$tmp" &&
    timeout 120 git --git-dir "$tmp" fetch -q --depth 1 "https://github.com/$url" "$sha" &&
    git --git-dir "$tmp" show FETCH_HEAD:.claude/install-plugins.sh
)
status=0
for marketplace in gb4pc-tools gb4pc-ersatz; do
    bash -c "$script" install-plugins.sh "$claude_dir/$marketplace" || status=$?
done
exit "$status"
