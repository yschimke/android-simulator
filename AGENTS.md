# AGENTS.md

This repository owns `android-simulator`: the Robolectric-backed Android app simulator runtime
(`simulator/core`, `simulator/wearable`, `simulator/mobile`, `simulator/wear`, `simulator/car`,
`simulator/gms-auth`, `simulator/firebase*`, `simulator/host`), its host controller and virtual
ADB/gRPC device CLI (`simulator/cli`), and the desktop `host-natives/` library recipes. Extracted
from [yschimke/compose-ai-tools](https://github.com/yschimke/compose-ai-tools).

## Enforced rules

- Git history attributes work only to the human committer. Never add an AI `Co-authored-by:`
  trailer or use an agent identity as author/committer, in a commit or in a PR title or body.
  [`agent-attribution-scan.sh`](.github/scripts/agent-attribution-scan.sh) is the definition, run
  by the local hooks (`scripts/install-git-hooks.sh`) and the `No Agent Attribution` workflow.
  `Yuri Schimke <yuri@schimke.ee>` is this repository's human identity; `github-actions[bot]` and
  `renovate[bot]` are exempt bot accounts.
- Branch names use `agent/...`.
- Commit subjects and PR titles use Conventional Commits; PRs are squash-merged and release-please
  reads the title.
- Run `./gradlew ktfmtFormat` before committing Kotlin changes; CI runs `ktfmtCheckAll`.
- The command table in `docs/SIMULATOR.md` and `clients/python/android_simulator/commands.py` are
  generated from `docs/schema/android-simulator-control.schema.json`: edit the schema, then run
  `python3 scripts/control_protocol.py`. The Python client's tests fail on a stale copy.
- A change to `ApkClassConverter` updates
  `simulator/core/src/main/resources/ee/schimke/composeai/simulator/ApkClassConverter.version`:
  bump `version` only when it changes what the converter writes (every cached conversion, on every
  machine and on sim.coo.ee, is redone once), and always set `source` (`ApkClassConverterVersionTest`
  fails on a stale one).
- Immediately before every push, fetch `origin main` and confirm the branch or PR has not merged.
- Open or update a PR automatically after a completed coding change. Merge only when explicitly
  requested.
- A PR that changes UI carries visual evidence of each state it changes: a `@Preview` when the UI
  is Compose, a preview shot or a screen capture otherwise. See
  [Visual evidence for UI changes](#visual-evidence-for-ui-changes).

## Visual evidence for UI changes

Every PR that changes what a person sees must show it: each state it adds or changes, after (and
before, for a change). That covers Compose UI, the service's pages, the desktop windows, the phone's
and watch's system UI, the MCP App (`simulator/cli/src/main/resources/simulator.html`) and plugin
panels. "Tests pass" is not evidence that a screen looks right. Use the first of these that fits:

1. **Compose UI: a `@Preview`.** Add or update a `@Preview` for each state, beside the composable,
   with the data that state needs. `compose-preview.yml` renders every preview on the PR, and its
   `Preview Changes` comment shows the ones that differ from main. Render it locally to check it
   before pushing, for example with the `compose-preview` skill.
2. **The service's pages, the desktop windows, the system UI: a preview shot.** Add or update the
   state in `WebPreviewShots.kt`, `DesktopPreviewShots.kt`, or `.github/sysui/sysui_shots.py` /
   `wear_shots.py`, so that `web-preview.yml`'s `UI previews` comment shows it before and after.
   If the UI's files are not in that workflow's `paths:`, add them, or the comment never runs.
   Render locally with the commands under [Building and testing](#building-and-testing).
3. **Anything else: a screen capture.** For UI no harness covers yet (the MCP App, a terminal's
   output), first consider adding it to one of the harnesses above, in the same PR. If that is out
   of scope, drive the real thing (Playwright for a page, at `deviceScaleFactor: 2`; the simulator's
   own `screenshot` for a device) and capture each state. Agents cannot upload images to GitHub, so
   hand the captures to the person you are working for. In the PR description, list each captured
   state and say where the images are, so the reviewer knows what was looked at.

A UI PR whose description has no evidence says why, for example "no visible change: the class was
renamed".

## Review guidelines

- **Do not report commit author, committer or `Co-authored-by:` findings.** Your review sandbox
  applies the pull request as a new commit under your own identity, so any identity you read from
  a local `git log` is yours, not the author's. Attribution is enforced by the
  `No Agent Attribution` CI gate; leave it out of reviews entirely.

## Building and testing

```sh
./gradlew ktfmtCheckAll check :simulator-cli:distTar
python3 -m unittest discover -s host-natives -p 'test_*.py'
python3 -m unittest discover -s clients/python/tests -p 'test_*.py'
python3 -m unittest discover -s scripts -p 'test_*.py'
python3 -m unittest discover -s fixtures -p 'test_*.py'   # needs PyYAML and jsonschema
```

Write new Kotlin tests as TestBalloon suites (`val XTest by testSuite { test("…") { … } }`), with
state made afresh for each test in a `testFixture`. Skip with Jupiter's `Assumptions`: TestBalloon
reports JUnit 4's `Assume` as a failure. Tests of the JUnit rule itself stay on JUnit 4.

PRs that touch the service's pages, the desktop windows or the phone's and watch's system UI get a `UI previews`
comment (`.github/workflows/web-preview.yml`): each state the PR changes, before and after. To
render them locally (`build/web-previews`, `build/desktop-previews`, `build/sysui-previews`,
`build/wear-previews`):

```sh
./gradlew :simulator-service:webPreviews                 # needs Playwright's Chromium
xvfb-run -a ./gradlew :simulator-cli:desktopPreviews     # needs a display
./gradlew :simulator-cli:installDist :samples:sysui:assembleDebug :samples:wearsysui:assembleDebug
python3 .github/sysui/sysui_shots.py --java <JDK 21> --faketime "2026-06-01 09:30:00" \
  --cli simulator/cli/build/install/android-simulator/bin/android-simulator \
  --apk samples/sysui/build/outputs/apk/debug/sysui-debug.apk --out build/sysui-previews
python3 .github/sysui/wear_shots.py --java <JDK 21> --faketime "2026-06-01 09:30:00" \
  --cli simulator/cli/build/install/android-simulator/bin/android-simulator \
  --apk samples/wearsysui/build/outputs/apk/debug/wearsysui-debug.apk --out build/wear-previews
```

## When an app misbehaves in the simulator

Start from a report, not a log. [`docs/design/SIMULATOR_TRIAGE.md`](docs/design/SIMULATOR_TRIAGE.md)
has the whole loop:

```sh
./gradlew :simulator-cli:installDist -Pandroid-simulator.bionic=true   # native code needs bionic
python3 scripts/apk_triage.py app.apk --seconds 120                    # build/triage/<apk>/report.md
ANDROID_SIMULATOR_TRACE=dlopen python3 scripts/apk_triage.py app.apk   # what native code loads
ANDROID_SIMULATOR_TRACE=frames python3 scripts/apk_triage.py app.apk   # its frame rate, each second
scripts/run-at.sh HEAD~1 host-natives --with host-natives/test_bionic_libc.py -- \
  python3 -m unittest host-natives.test_bionic_libc                    # the new test fails before
```

- **Where to start:** the report's `simulator` errors are what the simulator refused the app
  ([`SIMULATOR_ERRORS.md`](docs/design/SIMULATOR_ERRORS.md)).
- **Fix the gap for every app:** change the stand-in or the shadow, not the one app. Where the
  simulator has to say no, report it so the next triage names it.

## Fix the kind of fault, not the one case

A bug fix, or a change to a shadow, a stand-in or a native shim, looks for the same fault elsewhere
before the PR opens: other methods of the same class, other ways to reach the same stand-in, the
other engine. The PR's "Siblings" section (`.github/pull_request_template.md`) gives the command that
lists them and says what became of each: fixed here, an issue number, or why it is not the same
fault. It also names the check that fails for the next one. A long list is not a reason to grow the
PR: fix the ones that share the cause and file the rest. An agent opening a PR through the API gets
no template, so it copies the headings itself.

A reviewer writes their own search for the same question rather than running the PR's command, which
is text its author wrote, and says so when a sibling is missing from the list.

## Releasing

`release-please` cuts a draft release from the PR titles; `release.yml` builds and attaches
`android-simulator-<version>.tar.gz` (containing `bin/android-simulator`, `lib/`, `lib-simulator/`,
`lib-dex2jar/`, `lib-bionic/`, `lib-flutter/`, `lib-elfloader/`, and `lib-angle/`), then publishes the release.

`simulator-launch`, `simulator-plugin-api`, `simulator-testing` and `simulator-device` (every module
that applies `composeai.maven-publishing`) also go to Maven Central, each only in a release that
changes it: `.github/scripts/maven-publish-plan.sh` decides, and a comment on the release PR lists
what merging it publishes. A skipped artifact stays at its last version, so its newest version can be
older than the newest release.
