#!/usr/bin/env bash
# Which of ci.yml's heavy jobs a pull request can affect, as `lane=true|false` lines for
# $GITHUB_OUTPUT. Each lane names what it may ignore, so a new module or build file runs everything.
#
#   ci-lanes.sh                    every lane: a push to main, or a run started by hand
#   ci-lanes.sh <base> <head>      the lanes for what <head> changes since it left <base>
#
# An unreadable commit or an empty diff runs every lane too.
#
#   gradle        the simulator's tests and the Kotlin formatting
#   apps          the samples' and system apps' checks
#   distribution  the release's distTar
#   phone         the phone apps in the simulator: smoke runs, common checks, the reusable workflow
#   wear          the Wear widgets' smoke run
#   service       the hosted service, end to end
set -euo pipefail

base="${1:-}" head="${2:-}"
lanes=(gradle apps distribution phone wear service)

everything() {
  for lane in "${lanes[@]}"; do echo "$lane=true"; done
  exit 0
}

[ -n "$base" ] && [ -n "$head" ] || everything
base="$(git merge-base "$base" "$head" 2>/dev/null)" || everything

# --no-renames: a file moved out of a directory still counts as a change there.
changed() { git diff --name-only --no-renames "$base" "$head" -- "$@"; }
[ -n "$(changed .)" ] || everything

# What no Gradle job reads: prose, the release PR's files, and what has a workflow of its own. The
# Python job, which always runs, checks docs/schema and the scripts.
ignored=(
  ':!docs/**' ':!*.md' ':!LICENSE' ':!.release-please-manifest.json' ':!release-please-config.json'
  ':!.githooks/**' ':!.github/renovate.json' ':!.github/workflows/**' ':!.github/web-preview/**'
  ':!.github/benchmarks/**' ':!packaging/**' ':!fastlane/**' ':!scripts/**'
)
# What no running simulator reads besides: the service, the panels' previews, the standalone Rust
# broker, and the modules' own tests.
unrun=(
  "${ignored[@]}" ':!simulator/service/**' ':!simulator/controls-previews/**'
  ':!simulator/datalayer-broker/**' ':!simulator/*/src/test/**' ':!simulator/*/src/robolectricTest/**'
)
clients=(':!clients/**' ':!.github/simulator-selftest/**')
sysui=(':!.github/sysui/**' ':!samples/sysui/**' ':!samples/wearsysui/**')

# lane <name> <paths that always run it...> -- <pathspecs it ignores...>
lane() {
  local name="$1" always=(.github/workflows/ci.yml .github/scripts/ci-lanes.sh)
  shift
  while [ "$1" != -- ]; do always+=("$1"); shift; done
  shift
  if [ -n "$(changed "${always[@]}")" ] || [ -n "$(changed . "$@")" ]; then
    echo "$name=true"
  else
    echo "$name=false"
  fi
}

lane gradle -- "${ignored[@]}"
# samples/usb's androidTest builds on :simulator-device; no other app builds on the simulator.
lane apps simulator/device -- "${ignored[@]}" "${clients[@]}" ':!simulator/**' ':!host-natives/**' \
  ':!fixtures/**' ':!.github/sysui/**'
lane distribution -- "${unrun[@]}" "${clients[@]}" "${sysui[@]}" ':!samples/**' ':!fixtures/**'
lane phone .github/workflows/simulator-tests.yml -- "${unrun[@]}" "${sysui[@]}" \
  ':!simulator/wear/**' ':!simulator/wear-surfaces/**' ':!simulator/wear-complications/**' \
  ':!samples/wearwidgets/**' ':!samples/watchface/**' ':!samples/datalayer/**'
lane wear samples/wearwidgets .github/sysui/wear_widget_checks.py -- "${unrun[@]}" \
  "${clients[@]}" "${sysui[@]}" ':!samples/**'
lane service simulator/service samples/datalayer scripts/wire_check.py docs/schema -- \
  "${unrun[@]}" "${clients[@]}" "${sysui[@]}" ':!samples/**'
