#!/usr/bin/env bash
# Installs Debian packages on a hosted runner, refreshing the package lists and retrying when a
# package cannot be found or fetched: a runner whose apt index came back partial (a mirror mid-sync)
# otherwise fails the job with "Unable to locate package".
# Usage: apt-install.sh [apt-get install option]... <package>...
set -euo pipefail
[ "$#" -gt 0 ] || { echo "usage: $0 <package>..." >&2; exit 2; }
for attempt in 1 2 3; do
  # A third-party source the runner image carries (packages.microsoft.com, unsigned for a new
  # Ubuntu) fails the whole update while the Ubuntu mirrors' lists still refresh: install anyway,
  # and let a package that is really missing fail the install.
  sudo apt-get update -q -o Acquire::Retries=3 \
    || echo "::warning::apt-get update reported errors (attempt $attempt of 3); installing anyway"
  if sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -q -o Acquire::Retries=3 "$@"; then
    exit 0
  fi
  echo "::warning::apt-get could not install $* (attempt $attempt of 3)"
  # What the index knows of each package, for the log of a run that still fails.
  packages=()
  for arg in "$@"; do [[ "$arg" == -* ]] || packages+=("$arg"); done
  apt-cache policy "${packages[@]}" || true
  grep -rh '^[^#]' /etc/apt/sources.list /etc/apt/sources.list.d/ 2>/dev/null || true
  sleep $((attempt * 15))
done
echo "::error::apt-get could not install $*"
exit 1
