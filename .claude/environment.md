# GB4PC: Claude Code for Web: Environment Setup

## Quick start

```bash
git clone https://github.com/aunger/gallery-button-for-pixel-camera.git
cd gallery-button-for-pixel-camera
./gradlew assembleDebug          # debug APK → app/build/outputs/apk/debug/
./gradlew testDebugUnitTest      # unit tests
./gradlew :app:lintDebug         # Android Lint; all findings in app/build/reports/lint-results-debug.txt
./gradlew assembleRelease        # unsigned release APK
```

The `SessionStart` hook (`.claude/hooks/session-start.sh`) runs automatically
at session start and sets up the Claude Code plugins, the Android SDK and proxy configuration. See the
script for implementation details; each step is commented.

______________________________________________________________________

## Claude Code plugins (Step 0a)

The orchestrate development cycle, the `deep-planner` agent, the `PostToolUse` hooks, the GitHub REST helpers and the code-edit, PR-creation and writing skills come from [aunger/dot-and-tilde](https://github.com/aunger/dot-and-tilde)'s `orchestrate`, `github-supplement`, `bag-o-agents` and `agent-citizenship` plugins.
Modified copies of Claude Code's built-in `simplify` and `code-review` skills come from [aunger/ersatz](https://github.com/aunger/ersatz)'s `ersatz` plugin, as `/ersatz:simplify` and `/ersatz:code-review`.
`.claude/gb4pc-tools/.claude-plugin/marketplace.json` pins dot-and-tilde's plugins to one commit, `.claude/gb4pc-ersatz/.claude-plugin/marketplace.json` pins `ersatz` to one commit of its repository, and `.claude/install-plugins.sh` installs them at those commits.
There are two marketplaces because dot-and-tilde's install script refuses one that pins more than one repository.
`.claude/install-plugins.sh` keeps no install logic: it fetches dot-and-tilde's own `.claude/install-plugins.sh` at the commit `gb4pc-tools` pins and runs it with each marketplace directory in turn, as "Installing from a `SessionStart` hook" in the orchestrate plugin's `README.md` describes; the comment at the top of dot-and-tilde's script says what it does and prints.
A bump of the `gb4pc-tools` pin therefore brings a new install script with it, and `scripts/test_install_plugins.sh` tests only the fetch-and-run wiring here.
The hook's Step 0a runs `.claude/install-plugins.sh` in cloud sessions; elsewhere, or to retry, run it by hand.

- **Scope.** The installs are at local scope, recorded in this checkout's gitignored `.claude/settings.local.json`, so the plugins and their hooks are enabled in this repository only.
  A cloud session with more than one repository attached has their parent directory as its project, so neither this repository's `.claude/settings.json` (and the hook) nor its local-scope plugins load there; the plugins need a session with only this repository attached.
- **Network.** Every run makes a shallow `git fetch` of the pinned commit of `aunger/dot-and-tilde` from `github.com` (with a 120-second timeout), to get the install script; with git rather than from `raw.githubusercontent.com`, because a cloud environment may allow only `github.com`, which the plugins' own installs need anyway.
  A run that installs or moves a plugin then also fetches that plugin's pinned commit, from `aunger/ersatz` for `ersatz`.
- **Loading.** Claude Code loads plugins when it starts, and the hook runs after that, so a plugin the hook installs is missing from the session until the user runs `/reload-skills`.
  A plugin moved to a new pin keeps running its earlier version until Claude Code restarts.
  Until then, the github-supplement hooks (the scratchpad rule given to each agent, the read-back of GitHub writes, the fetch after a sub-agent, and the scratchpad check) do not run.
  When `.claude/settings.local.json` turns off any plugin a marketplace lists, the script changes nothing in that marketplace, so a bump of its pin does not reach this checkout until the plugin is turned back on; its output names the plugins with the `claude plugin enable` command for each.
  The script's output, one line per marketplace, reaches the session's context and names the plugins it installed or moved, or says they were already installed.
  Its advice to ask for `/reload-skills` or a restart is given only inside Claude Code, which sets `CLAUDECODE=1` in its Bash tool and hooks.
- **Failure.** A failed run on one marketplace does not stop the run on the other.
  The hook reports a failed run, including a failed fetch or an unreadable `.claude/settings.local.json`, on its Step 0a line and goes on with the Android setup; run `.claude/install-plugins.sh` from the Bash tool to see the error.

______________________________________________________________________

## The environment Setup script (optional)

`.claude/setup-environment.sh` is the checked-in copy of the block that goes in the **Setup script** field of the Claude Code for Web environment configuration (issue #792).
That field runs as root once per environment build, before any session starts, and its filesystem output is cached across sessions.

It is optional.
Without it, sessions still work: the `SessionStart` hook provisions everything a build needs on its own.
With it, two things stop being luck:

- **The Gradle distribution.** The hook cannot cache it across sessions, so every session re-downloads it from `services.gradle.org`, which redirects to a `github.com` release asset. Whether the session proxy allows that has been observed to vary (hard-blocked in 2026-07 sessions, open in 2026-08 ones; see the comments on #774). The Setup script seeds the wrapper's own cache, so `./gradlew` starts offline.
- **The JDK.** The base image ships JDK 21; CI and the generator workflow build on Temurin 17. The Setup script installs Temurin 17 to `/opt/java/temurin-17`, and the hook (STEP 0b) points `JAVA_HOME` there when it finds it. This matches CI at the major version, which is what makes a local run reproduce CI's Java behaviour; the workflows ask for `java-version: '17'` and float to the newest 17.x, while the script pins an exact build, so patch levels will diverge and nothing detects that.

It also provisions the Android SDK once into the cached image instead of once per session, using the same pins as the hook, whose skip guards then turn those steps into fast no-ops.

The Setup script and the session must agree on one home directory, because the wrapper looks for its cached distribution under the session's home.
Here they do: sessions run as root with `HOME=/root`, which the script's default follows.

The script cannot confirm that agreement, and does not try to.
It fails only when the resolved home does not exist, which is not the case that matters: if sessions move to another user while the Setup script still runs as root, `/root` is a perfectly good directory, so the script would seed `/root/.gradle`, report success, and provision a home no session ever reads.
What it does instead is state its answer, as the first line of its output:

```text
[setup-environment] Provisioning for session home /root (owner root)
```

So if sessions ever run as a different user, set `SESSION_HOME` in the pasted block.
Nothing will stop you if you forget; that log line is the only place it shows, which is why it is worth reading in the build log (see "Reading the build log" below) after a rebuild.

### Installing it

Paste the entire contents of `.claude/setup-environment.sh` into the environment's Setup script field and save it, then start a new session in that environment.
That is what "rebuild the environment" means in this repository; the environment settings have no rebuild control.

Per Anthropic's [environment caching](https://code.claude.com/docs/en/cloud-environments#environment-caching) docs, read on 2026-10-09:

- The Setup script runs again, to rebuild the environment cache, when the environment's Setup script or allowed network hosts change, and when the cache expires after roughly seven days.
  The cache is a snapshot of the filesystem the script leaves, and new sessions start from it without running the script.
- A session that already exists picks up the change only if its VM was reclaimed and is rebuilt; one restored after being idle does not run the Setup script.
  Start a new session to apply it.

The same page's [script requirements](https://code.claude.com/docs/en/cloud-environments#script-requirements) set two limits:

- **The script must exit zero.** A non-zero exit stops the session from starting; its output was then shown in place of the session (#1273).
  This script exits non-zero on purpose when it cannot provision correctly: a required command is missing, the session home is not a directory, a download fails or fails its pinned checksum, an archive lacks the expected `bin/java` or `bin/gradle`, or Step 3c cannot install the SDK packages.
- **It must finish within roughly five minutes**, or the environment is not cached, and new sessions do not start from a snapshot of it.
  The `Complete in <N>s` line of the build log (see "Reading the build log" below) says how long the script itself took.

The script is idempotent: each step skips only when the work is already done *at the pinned version*, so a run over an image that already holds a different version reinstalls rather than reporting a stale install as present.
Whether a rebuild starts from the previous snapshot or from the base image is not documented; the build log's `--skip` lines show which steps found their work already done.

### Reading the build log

A failed run's output is shown in place of the session, but a successful run's output is shown nowhere (#1278).
So the script also writes every line it prints itself to `/var/log/gb4pc-setup-environment.log`.
The environment cache is a snapshot of the filesystem the script leaves, so every session started from that cache has the file; read it from any of them with `cat /var/log/gb4pc-setup-environment.log`.

- The first line names when the run started, in UTC.
- The rest are the script's `[setup-environment]` lines, in order: the session home it provisioned for, the `Network:` lines, and each step's result.
- A run that succeeded ends with a `Complete in <N>s` line, so `tail -n 1 /var/log/gb4pc-setup-environment.log` shows whether it did.
  `<N>` is the script's own run time in seconds, to compare with the roughly five minutes within which setup must finish for the environment to be [cached](https://code.claude.com/docs/en/cloud-environments#environment-caching).
  It does not count any setup the platform does around the script.

The file holds only the lines the script prints through its `log()` function, not the output of the tools it runs.
That is deliberate: the JVM prints its whole `JAVA_TOOL_OPTIONS` (`Picked up JAVA_TOOL_OPTIONS: ...`) each time `sdkmanager` starts, unfiltered (#1276), and in sessions that value carries the proxy's credentials (see "Environment variables" below).
Copying the tools' output would risk writing a credential into the image every session starts from, while the script's own lines say only whether a proxy URL has credentials.
The one extract of tool output in the file is on a Step 3c failure: the script relays the top-level `Exception` and `Caused by` lines from `sdkmanager --list --verbose` through `log()`, a filter that drops the `Picked up` line.

If the file is absent, either no Setup script ran, the pasted copy predates the log, or the script could not write the file (it then prints a warning and carries on, since a failing script would stop the session from starting).
To tell those apart from a session, check for the JDK the script installs: `/opt/java/temurin-17/bin/java` exists only when a Setup script installed it.
The `SessionStart` hook reports the same thing on its Step 0b line, which names `/opt/java/temurin-17` (`Step 0b: JAVA_HOME=/opt/java/temurin-17`) only when it found that JDK, and says `no Setup-script JDK` otherwise.

### Keeping it in sync

The pasted copy lives in a web form that CI cannot read, so **re-paste it whenever `.claude/setup-environment.sh` changes**, most importantly on a Gradle version bump, and start a new session to rebuild (see "Installing it").
A stale copy fails quietly: it seeds the previous distribution, the wrapper ignores it, and sessions silently go back to downloading.

`scripts/test_setup_environment.sh` guards the half CI can see.
It fails the build when the committed copy drifts from `gradle/wrapper/gradle-wrapper.properties` (version, distribution URL, checksum) or from `.claude/hooks/session-start.sh` (command-line tools URL, `ANDROID_HOME`, SDK package list, license hashes, Temurin path), when the checksum verification stops being fail-closed, when the wrapper cache path stops matching the one the wrapper actually reads, when a step would skip its work on an image already holding a different version, when `sdkmanager` would run without the proxy and trust store described under "`sdkmanager` in the Setup phase" below, or when the build log stops holding every line the script prints or starts holding the output of the tools it runs.
`scripts/ci/test_sdk_package_sites.py` adds that the SDK package list holds a platform for every module's `compileSdk`, and that no workflow's `sdkmanager` call or `setup-android` `packages` input installs a platform, build-tools or `platform-tools` package the list lacks; `gradle/README.md` covers it under "`compileSdk` -- SDK platform pin".

### What it deliberately does not do

- It never regenerates `gradle/verification-metadata.xml`. The generator workflow is that file's only provenance (#774).
- It provisions no emulator. The E2E suites need KVM, which web sessions do not have, so they stay CI-only.
- It installs no pip packages (#806). Both hash-pinned locks (`scripts/lint/requirements-lint.txt` and `scripts/requirements.txt`) are installed per session by the hook, into the session user's `~/.local`. Seeding them here would inherit the `SESSION_HOME` guess above, and a wrong guess would be invisible: the session would simply install them itself and look no different, where a mis-seeded Gradle at least shows up as a download. It would also put a second copy of the marker logic in a script CI can only partly verify, and to be coherent it would have to seed both locks, including the much larger lint one (about 31 MB installed, nearly all of it `ruff`). What that buys back is one `pip install` per session, about 5 MB installed for the helper deps and about 31 MB for the lint tools, from PyPI, which is not the path that has actually proved flaky here. That is the same cost this script exists to eliminate for the ~130 MB Gradle distribution and ~190 MB JDK, at a scale where it does not pay.
- It never trusts a hash published by whatever served the bytes. `GRADLE_DIST_DOWNLOAD_URL` and `TEMURIN_DOWNLOAD_URL` can redirect those *downloads* to a mirror if a host is blocked; the pinned SHA-256 still gates what that mirror serves.

### What is and is not checksummed

The script makes three downloads, and two of them are checksum-pinned:

| Download                   | Step | Verification                                 |
| -------------------------- | ---- | -------------------------------------------- |
| Gradle distribution        | 2    | SHA-256 pinned in the script, fail-closed    |
| Temurin 17                 | 1    | SHA-256 pinned in the script, fail-closed    |
| Android command-line tools | 3a   | **Not checksummed**; version-pinned URL only |

The command-line tools are the exception because Google publishes no stable checksum for that archive, and the SDK packages `sdkmanager` subsequently fetches are verified by `sdkmanager` against its own repository manifest.
This is the same trust boundary the `SessionStart` hook and the generator workflow already operate on (#774).
It is stated explicitly because "everything here is checksummed" would be false, and this is the wrong place to be loose about which bytes are verified.

The Gradle pin in particular carries more weight than it looks.
The wrapper verifies a distribution it downloads against `distributionSha256Sum`, but a distribution it finds already installed is taken as given, and the zip is deleted once unpacked, so nothing is left to re-check.
Seeding the cache moves that verification from the wrapper into the Setup script, which is why the script's check is fail-closed and why its pin is guarded by `scripts/test_setup_environment.sh`.

### `sdkmanager` in the Setup phase

`sdkmanager` is a Java program, and Java does not share `curl`'s network configuration, so the `curl` downloads of Steps 1 to 3a succeeding does not show that Step 3c can reach `dl.google.com` (#1273).
Where `JAVA_TOOL_OPTIONS` does not already set them, the script gives Java two things `curl` has:

- **The proxy.** `curl` honours both `HTTPS_PROXY` and `https_proxy`, but `sdkmanager` reads only `HTTPS_PROXY`, and Java itself reads neither.
  The script sets `https.proxyHost` and `https.proxyPort` from whichever is set, preferring `HTTPS_PROXY`.
- **The trust store.** Temurin trusts only its bundled `cacerts`; `curl` trusts the system store, which on this image also holds the environment's own proxy CAs.
  The script points Java at `/etc/ssl/certs/java/cacerts`, the system store in Java's format and the one sessions' `JAVA_TOOL_OPTIONS` name, when that file is readable.
  When it is not, Java keeps its own bundled `cacerts`, and the script logs a `Network:` line saying so.

Settings `JAVA_TOOL_OPTIONS` already carries are kept, apart from `*.google.com` in `nonProxyHosts`, which is stripped as the hook's step 0 does.
The script logs the proxy variables (host and port, and whether credentials are present, never the credentials) and the Java network options it runs `sdkmanager` with, on lines beginning `Network:`.
If Step 3c still fails, it prints the exceptions `sdkmanager --list --verbose` reports, which name the cause that `sdkmanager`'s own "IO exception while downloading manifest" leaves out.

CI checks that the script hands these settings to `sdkmanager`, but cannot check that they are right for the real Setup phase; only an environment rebuild exercises that.

______________________________________________________________________

## Environment variables

| Variable            | Value                      | Set by             | Notes                                                         |
| ------------------- | -------------------------- | ------------------ | ------------------------------------------------------------- |
| `ANDROID_HOME`      | `/home/user/android-sdk`   | hook + `~/.bashrc` | Required by Gradle Android plugin and `adb`                   |
| `JAVA_HOME`         | `/opt/java/temurin-17`     | hook (§0b)         | Only when the Setup script provisioned it; else image default |
| `JAVA_TOOL_OPTIONS` | *(modified, not replaced)* | hook + `~/.bashrc` | Strips `*.google.com` from `nonProxyHosts` (see script §0)    |
| `PATH`              | `+$ANDROID_HOME/...`       | hook + `~/.bashrc` | Adds `sdkmanager`, `adb` to path                              |
| `GITHUB_TOKEN`      | *(fine-grained PAT)*       | container          | REST API via `curl`; from a worktree, only inside a script    |

`~/.bashrc` carries the same fixes for interactive terminal sessions.
The proxy credentials in `JAVA_TOOL_OPTIONS` are a session-scoped JWT injected
by the container; never hard-code them.

______________________________________________________________________

## Troubleshooting

| Symptom                                                         | Cause                                               | Fix                                                    |
| --------------------------------------------------------------- | --------------------------------------------------- | ------------------------------------------------------ |
| `UnknownHostException: dl.google.com`                           | `*.google.com` in `nonProxyHosts`, no direct DNS    | Hook §0 fixes this; check `~/.bashrc` for terminal use |
| `407 Proxy Authentication Required`                             | Java 9+ doesn't auto-register proxy `Authenticator` | Hook §1 writes `~/.gradle/init.d/proxy-auth.gradle`    |
| `Failed to find package 'platform-tools'`                       | sdkmanager can't fetch repo manifest                | Same root cause as above                               |
| Setup script Step 3c: `IO exception while downloading manifest` | Java's proxy or trust store, in the Setup phase     | Read its `Network:` lines and the causes it prints     |
| `Failed to install ... licences have not been accepted`         | Missing `$ANDROID_HOME/licenses/` files             | Hook §2b writes them; or run `sdkmanager --licenses`   |
| Build picks up wrong SDK                                        | `ANDROID_HOME` unset or wrong                       | Check `local.properties` and `ANDROID_HOME`            |

______________________________________________________________________

## Linting and formatting

The `SessionStart` hook installs and wires up the linting stack automatically (steps 3a-3c).
No manual setup is needed.
There is no `pre-commit` framework: every tool is installed from a trusted package registry, pinned to an exact version, and run from a checked-in git hook (`scripts/git-hooks/pre-commit`) via `scripts/lint/lint.sh`.
Nothing is git-cloned or fetched from GitHub Releases at commit time (issue #667).

### Tools installed at session start

| Tool              | Step | Source                                             | Purpose                                                                     |
| ----------------- | ---- | -------------------------------------------------- | --------------------------------------------------------------------------- |
| `ktlint`          | 3a   | Maven Central (`ktlint-cli` JAR, SHA-256 verified) | Kotlin formatting; wrapper at `~/.local/bin/ktlint` runs the JAR via `java` |
| Python lint tools | 3b   | PyPI (`scripts/lint/requirements-lint.txt`)        | `ruff`, `pre-commit-hooks` checks, `mdformat` + plugins; in `~/.local/bin`  |
| git hook          | 3c   | `core.hooksPath` = `scripts/git-hooks`             | runs `scripts/lint/lint.sh` on staged files on every `git commit`           |

That table is the lint stack only, not everything the hook installs: step 4 also installs the Python helper scripts' runtime dependencies, covered in its own section below.

The `ktlint` JAR is stored under `~/.local/lib/ktlint/`.
`ruff` version tracks the ruff-pre-commit pin (issue #673); `pre-commit-hooks` is the same upstream project as before, now installed from PyPI instead of cloned, and exposes each generic check as a console script.

`scripts/lint/requirements-lint.txt` is a fully resolved lock: every package, top-level and transitive, is pinned to an exact version and a SHA-256 hash, and pip installs it with `--require-hashes` so a substituted or tampered wheel is rejected (issue #699).
Edit the top-level pins in `scripts/lint/requirements-lint.in` and regenerate the lock with the `uv pip compile` command recorded in that file's header.
Regeneration is also how a transitive security fix reaches a lock, and the plain command will not pick one up; the `--upgrade` note in that header explains why (issue #788), and the same note appears in the other two `.in` files.
`uv` is not installed by the session-start hook; install it first with `pip install uv`.

### Checks run by `scripts/lint/lint.sh`

`scripts/lint/lint.sh` is the single source of truth for "run the linters".
It takes an explicit file list (the git hook passes the staged set) or `--all` to lint the whole tree.

| Check                       | Files             | Behavior                                            |
| --------------------------- | ----------------- | --------------------------------------------------- |
| `trailing-whitespace-fixer` | text              | removes trailing spaces                             |
| `end-of-file-fixer`         | text              | ensures files end with a newline                    |
| `check-yaml`                | `*.yaml`, `*.yml` | validates YAML syntax                               |
| `check-toml`                | `*.toml`          | validates TOML syntax                               |
| `check-merge-conflict`      | all               | blocks accidental conflict markers                  |
| `check-added-large-files`   | staged            | blocks large file commits                           |
| `ruff`                      | `*.py`            | lint + auto-fix (rules in `ruff.toml`), then format |
| `mdformat`                  | `*.md`            | format; `--wrap keep --number`; auto-corrects       |
| `ktlint`                    | `*.kt`, `*.kts`   | format; auto-corrects in place                      |

When a hook modifies a file, the agent did not cause that change--
stage the modified files and commit again.
The hook lints the working-tree copy of each staged file rather than stashing unstaged changes first, so a partially staged file is linted as it sits in the working tree.

### Requirements audit (CI only)

`.github/workflows/dependency-audit.yml` runs the `dependency-audit` action of [aunger/vcs-automation](https://github.com/aunger/vcs-automation) on PRs, on pushes to `main`, and weekly.
It discovers every `scripts/**/requirements*.txt` and runs `pip-audit` over the pins in each, so a lock added later is audited without being registered anywhere (issue #804).
That covers both locks the session-start hook installs.

The action installs `pip-audit` from a hash-pinned lock of its own, in a virtual environment, so this repository keeps no lock for it and sessions do not provision it.
This repository's audit does not cover that lock.
vcs-automation's own CI audits it weekly, and its Dependabot bumps it there.
A fixed version reaches this repository when the workflow's pin moves to a vcs-automation release that has it; Dependabot's `github-actions` entry proposes that move for each new release tag.

The check fails on any finding without an entry in `scripts/ci/requirements-audit-ignore.toml`, and equally on any entry in that file that is *no longer* reported.
The second half is the point: a stale entry usually means an upstream cap lifted, which is when the reasoning it records needs re-reading.
Entries are per-lock and must state both why the finding is tolerated and what would make the entry unnecessary; the action's `README.md` documents the format.
This list is not the Dependabot dismissal list and is not kept in sync with it--the two advisory databases do not carry the same set.

Take a fix by regenerating the affected lock with `--upgrade` (see the note in each `.in` file header), not by adding an ignore entry.

______________________________________________________________________

## Python helper-script dependencies

The Python helper scripts' runtime deps (`defusedxml`, `requests`, `PyYAML`) come from `scripts/requirements.txt`, a hash-pinned lock (top-level pins in `scripts/requirements.in`), installed with `--require-hashes` (issue #723).
Regenerate the lock with the `uv pip compile` command recorded in that `.in` file's header.

Both sides install it: CI in `.github/workflows/build.yml`, and the `SessionStart` hook in step 4 (issue #806).
The session install is what makes the whole test suite runnable in a session; without it, four of the Python test modules and `scripts/ci/test-support/test_summarize_preflight_integration.sh` fail with `No module named 'defusedxml'` whatever the change under test is.
The hook returns immediately unless `CLAUDE_CODE_REMOTE=true`, so a checkout on your own machine is not covered by it: install the lock there yourself with `pip install --force-reinstall --require-hashes -r scripts/requirements.txt`, the command CI runs.
The install also makes the versions this repository declares the ones a session runs: `requests` and `PyYAML` happen to resolve from the base image, so a change there would extend the same failure to them with no other signal.
`--force-reinstall` is what guarantees that: without it, pip leaves a package alone when the runner image already ships the pinned version, and CI would silently run the image's copy instead of the artifact the lock names (issue #810).
CI and the hook now match on both `--require-hashes` and `--force-reinstall`; only `--user` differs, because CI has no per-session home to isolate into and installs straight into the runner's own site (`build.yml`'s `shell-tests` job installs the lint lock into a dedicated venv instead, where `--user` is not even valid; `lint.yml` relies on `sysconfig`'s own scripts path, which a `--user` install would not populate).
`scripts/test_install_pinned_requirements.sh` case (i) checks every CI install line still carries `--force-reinstall`.

Steps 3b and 4 both install through `scripts/install-pinned-requirements.sh`, which records the SHA-256 of the lock it installed under `~/.local/share/gb4pc/`.
A re-run against an unchanged lock is therefore a no-op, an edited lock reinstalls, and a failed install writes no marker and is retried.
That marker sits in the session's own home rather than in the cached image, so it makes the hook cheap to re-run within a container; it does not carry across sessions, and a later session installs again.
`scripts/test_install_pinned_requirements.sh` covers that behavior, and fails the build if `build.yml` installs a lock the hook does not.

______________________________________________________________________

## GitHub MCP tool quirks

### `issue_write labels: []` is a silent no-op

Calling `mcp__github__issue_write` with `labels: []` to clear all labels returns a
success-looking response (`{"id":"...","url":"..."}`) but **does not change any labels**.
The MCP tool appears to filter out empty arrays before building the API request body,
so the `labels` field is never sent and all existing labels remain.

**Evidence (empirically verified 2026-05):**

- `labels: ["planning needed"]` → correctly replaces ALL labels with just that one
  (REPLACE semantics; "orchestrate" was removed in the same call). Non-empty arrays work.
- `labels: []` → no change; all labels remain. Confirmed by a follow-up `get_labels` read.

**Implication:** There is no way to remove *all* labels from an issue using
`mcp__github__issue_write` alone. To drop N−1 labels, set `labels` to the one label
you want to keep. The last remaining label cannot be removed via this tool, but
`GITHUB_TOKEN` can remove it directly against the labels sub-resource endpoint; see
"`GITHUB_TOKEN` can write labels" below, which supersedes the read-only finding this
section used to state here.

### `GITHUB_TOKEN` can write labels (supersedes the 2026-05 finding above)

The 2026-05 empirical test above found that `GITHUB_TOKEN` returned 403 on `DELETE`
and `PATCH` against the Issues API, and concluded the token was read-only for
issue/PR writes. That conclusion does not hold for the labels sub-resource
endpoints.

**Re-verified 2026-07 (issue #710 / PR #717):** `POST /issues/{n}/labels` (add) and
`DELETE /issues/{n}/labels/{name}` (remove) both succeed with `GITHUB_TOKEN`.
A round trip on issue #710's own `P3` label, made with github-supplement's
`update_gh_labels.sh` (which `gh_label.py` has since replaced), was confirmed by a
follow-up `get_labels` read after each call.
github-supplement's `gh_label.py` (`--labels` to add, `--no-labels` to remove)
relies on this, and is the supported way to add or remove specific labels without
the replace-all behavior of `mcp__github__issue_write` (see "Labels" in the
orchestrate plugin's Orchestrator skill).

Why the 2026-05 finding differed is unconfirmed: either the fine-grained PAT's
permissions changed since then, or the original 403 was specific to `PATCH /issues/{n}` (updating the issue resource itself) rather than the labels
sub-resource endpoints this script uses. Treat the write-permission boundary as the
labels sub-resource only; do not assume other Issues/PR API writes succeed with
`GITHUB_TOKEN` without testing them individually.

### Always verify writes with a follow-up read

`mcp__github__issue_write` (and similar write tools) return `{"id":"...","url":"..."}`
regardless of whether the underlying change was applied. The stripped response gives
no signal about what actually changed. **Always follow a write with a confirming
`issue_read`** (e.g. `method: "get_labels"`) before reporting success.

### GitHub MCP "requires re-authorization (token expired)" on write

Write operations (`add_issue_comment`, `issue_write`, etc.) occasionally fail with the following error while reads on the same resource succeed:

```text
MCP server "github" requires re-authorization (token expired)
```

#### Possible workaround (not guaranteed, appears to work)

If writes fail with this error, try performing any `issue_read` first, then immediately retry the write.
Do not interpret this as "no blind writes" enforcement.

#### Observations

`$GITHUB_TOKEN` is a fine-grained PAT (`github_pat_...` format), not a JWT.
It is stable across sessions and does not change mid-session or after MCP reads/writes.
The "token expired" error therefore **does not refer to `GITHUB_TOKEN` expiring**.
The MCP server manages its own internal credentials separately from this environment variable.
The mechanism is unknown, but reads appear to succeed via a cached path while writes require a live MCP session token.
A successful read call appears to unblock subsequent writes.

______________________________________________________________________

## Read GitHub Actions job logs

Both recipes below are refused from a worktree-isolated agent, whose sandbox rejects a Bash command it cannot verify keeps `git` inside the worktree.
The `git` it matches here is the one inside `GITHUB_TOKEN`; neither `curl` nor the REST API is the trigger.
It reads only the text submitted to Bash, but the same command runs from inside a script; github-supplement's [`bin/update_gh_labels.sh:118`](https://github.com/aunger/dot-and-tilde/blob/e177b9a90d20a1918152eb677b5057d0b9477896/plugins/github-supplement/bin/update_gh_labels.sh#L118) carries the identical `Authorization` header.
`mcp__github__get_job_logs` is the other route.

```bash
# List jobs for a workflow run (to get job IDs):
curl -s -H "Authorization: Bearer $GITHUB_TOKEN" \
  -H "Accept: application/vnd.github+json" \
  "https://api.github.com/repos/aunger/gallery-button-for-pixel-camera/actions/runs/{run_id}/jobs"

# Fetch the log for a specific job:
curl -s -L -H "Authorization: Bearer $GITHUB_TOKEN" \
  -H "Accept: application/vnd.github+json" \
  "https://api.github.com/repos/aunger/gallery-button-for-pixel-camera/actions/jobs/{job_id}/logs"
```
