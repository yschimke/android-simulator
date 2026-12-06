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
- Immediately before every push, fetch `origin main` and confirm the branch or PR has not merged.
- Open or update a PR automatically after a completed coding change. Merge only when explicitly
  requested.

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
python3 -m unittest discover -s fixtures -p 'test_*.py'   # needs PyYAML and jsonschema
```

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

## Releasing

`release-please` cuts a draft release from the PR titles; `release.yml` builds and attaches
`android-simulator-<version>.tar.gz` (containing `bin/android-simulator`, `lib/`, `lib-simulator/`,
`lib-dex2jar/`, and `lib-bionic/`), then publishes the release.
