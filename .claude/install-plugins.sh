#!/usr/bin/env bash
# .claude/install-plugins.sh: install the plugins .claude/gb4pc-tools lists, at local
# scope for this checkout, or move them to the commit it pins.
#
# This repository keeps none of the install logic. These lines fetch aunger/dot-and-tilde's
# own .claude/install-plugins.sh at the commit .claude/gb4pc-tools pins, and run it with
# that marketplace directory as its argument. They are the lines of "Installing from a
# `SessionStart` hook" in the orchestrate plugin's README, except that the marketplace
# is found beside this file rather than through $CLAUDE_PROJECT_DIR, so a person can run
# it by hand without setting that. See the comment at the top of dot-and-tilde's script
# for what it does and prints: stdout is one line, which the hook passes into the
# session's context.
#
# The session-start hook's Step 0a runs it in cloud sessions; anywhere else, or to retry,
# run it by hand. Every run fetches the pinned commit from github.com, with git, because
# a cloud environment may allow only github.com. scripts/test_install_plugins.sh checks
# this wiring.
#
# Exit status: dot-and-tilde's script's, or non-zero with nothing installed when the
# marketplace cannot be read or the fetch fails.

set -euo pipefail

marketplace_dir="$(dirname "${BASH_SOURCE[0]}")/gb4pc-tools"
script=$(
    tmp=$(mktemp -d) && trap 'rm -rf "$tmp"' EXIT &&
    read -r url sha < <(python3 -c 'import json, sys; s = json.load(open(sys.argv[1]))["plugins"][0]["source"]; print(s["url"], s["sha"])' "$marketplace_dir/.claude-plugin/marketplace.json") &&
    git init -q --bare "$tmp" &&
    timeout 120 git --git-dir "$tmp" fetch -q --depth 1 "https://github.com/$url" "$sha" &&
    git --git-dir "$tmp" show FETCH_HEAD:.claude/install-plugins.sh
)
exec bash -c "$script" install-plugins.sh "$marketplace_dir"
