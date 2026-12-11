#!/usr/bin/env bash
# Runs a command against another commit's copy of some paths, with today's version of other files
# laid over it: the way to show that a new test fails without the fix it comes with.
#
#   scripts/run-at.sh HEAD~1 host-natives --with host-natives/test_bionic_libc.py -- \
#     python3 -m unittest host-natives.test_bionic_libc
#
# <ref>'s <path>s are extracted to a fresh directory (git archive, so the working tree, the index
# and the branch are left alone), each --with file is copied over them from the working tree, and
# the command runs there. Its exit status is this script's; the directory is kept and printed, for
# a second look. docs/design/SIMULATOR_TRIAGE.md, "Prove the fix".
set -euo pipefail

if [[ $# -lt 3 ]]; then
  sed -n '2,11p' "$0" | sed 's/^# \{0,1\}//'
  exit 2
fi

root=$(git rev-parse --show-toplevel)
ref=$1
shift
paths=()
with=()
while [[ $# -gt 0 && $1 != -- ]]; do
  if [[ $1 == --with ]]; then
    with+=("$2")
    shift 2
  else
    paths+=("$1")
    shift
  fi
done
[[ ${1:-} == -- ]] || { echo "run-at.sh: no -- before the command" >&2; exit 2; }
shift
[[ ${#paths[@]} -gt 0 ]] || { echo "run-at.sh: name the paths to take from $ref" >&2; exit 2; }

work=$(mktemp -d "${TMPDIR:-/tmp}/run-at.XXXXXX")
git -C "$root" archive "$ref" -- "${paths[@]}" | tar -x -C "$work"
for file in ${with[@]+"${with[@]}"}; do
  mkdir -p "$work/$(dirname "$file")"
  cp "$root/$file" "$work/$file"
done
over=""
if [[ ${#with[@]} -gt 0 ]]; then over=" (with the working tree's ${with[*]})"; fi
echo "run-at.sh: $(git -C "$root" rev-parse --short "$ref")'s ${paths[*]}$over, in $work" >&2
cd "$work"
status=0
"$@" || status=$?
echo "run-at.sh: exit $status" >&2
exit "$status"
