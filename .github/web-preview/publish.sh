#!/usr/bin/env bash
# Publishes the UI previews (`:simulator-service:webPreviews`, `:simulator-cli:desktopPreviews`,
# merged by web_preview.py) rendered into $1.
#
# On a push to main: they become the baseline, the whole of branch `web-preview/main`.
# On a pull request: they replace `pr-<number>/` on branch `web-preview/pr`, and the PR's
# `<!-- web-preview -->` comment (web_preview.py) shows each state it changes beside main's.
#
# Each publish is one commit with no parent, pushed with a lease, so the branches hold only the
# latest renders; comments link images by commit, so an older comment keeps its own.
#
# Needs GH_TOKEN (contents: write, pull-requests: write), REPO (owner/name), HEAD_SHA, and PR on a
# pull request.
set -euo pipefail

renders=$(cd "$1" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
git -C "$work" init -q
# WEB_PREVIEW_REMOTE: another remote, for trying this out against a local repository.
git -C "$work" remote add origin \
  "${WEB_PREVIEW_REMOTE:-https://x-access-token:${GH_TOKEN}@github.com/${REPO}.git}"
export GIT_AUTHOR_NAME="github-actions[bot]" GIT_COMMITTER_NAME="github-actions[bot]"
export GIT_AUTHOR_EMAIL="41898282+github-actions[bot]@users.noreply.github.com"
export GIT_COMMITTER_EMAIL="$GIT_AUTHOR_EMAIL"
raw="https://raw.githubusercontent.com/${REPO}"

# The commit branch $1 is at, fetched; empty when there is no such branch.
fetch() {
  if git -C "$work" fetch -q --depth 1 origin "refs/heads/$1" 2>/dev/null; then
    git -C "$work" rev-parse FETCH_HEAD
  fi
}

# Put the renders at $2 (a directory prefix ending in /, or empty for the whole tree) on branch $1,
# keeping the rest of it. Prints the new commit.
publish() {
  local branch=$1 prefix=$2 attempt old tree commit
  for attempt in 1 2 3 4; do
    old=$(fetch "$branch")
    export GIT_INDEX_FILE="$work/index"
    rm -f "$GIT_INDEX_FILE"
    if [ -n "$old" ] && [ -n "$prefix" ]; then
      git -C "$work" read-tree "$old"
      git -C "$work" ls-files -z -- "$prefix" | xargs -0 -r git -C "$work" update-index --force-remove --
    fi
    for file in "$renders"/*.png "$renders"/*.gif "$renders"/index.json; do
      [ -e "$file" ] || continue
      git -C "$work" update-index --add --cacheinfo \
        "100644,$(git -C "$work" hash-object -w "$file"),$prefix$(basename "$file")"
    done
    tree=$(git -C "$work" write-tree)
    unset GIT_INDEX_FILE
    commit=$(git -C "$work" commit-tree "$tree" -m "UI previews of ${HEAD_SHA}")
    if git -C "$work" push -q --force-with-lease="refs/heads/$branch:$old" origin \
      "$commit:refs/heads/$branch" 2>/dev/null; then
      echo "$commit"
      return 0
    fi
    echo "web-preview: $branch moved; retrying ($attempt)" >&2
    sleep $((attempt * 3))
  done
  echo "web-preview: could not push $branch" >&2
  return 1
}

if [ -z "${PR:-}" ]; then
  commit=$(publish web-preview/main "")
  python3 "$here/web_preview.py" comment --after "$renders" --after-url "$raw/$commit" \
    --head "$HEAD_SHA" --out "$work/body.md"
  cat "$work/body.md" >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
  exit 0
fi

base=$(fetch web-preview/main)
before=""
if [ -n "$base" ]; then
  before="$work/before"
  mkdir -p "$before"
  git -C "$work" archive "$base" | tar -x -C "$before"
fi
commit=$(publish web-preview/pr "pr-$PR/")
python3 "$here/web_preview.py" comment --after "$renders" --before "$before" \
  --after-url "$raw/$commit/pr-$PR" --before-url "$raw/$base" --head "$HEAD_SHA" \
  --out "$work/body.md"
cat "$work/body.md" >> "${GITHUB_STEP_SUMMARY:-/dev/null}"

# One comment per PR, edited in place.
existing=""
for page in 1 2 3 4 5 6 7 8 9 10; do
  ids=$(gh api "repos/$REPO/issues/$PR/comments?per_page=100&page=$page" \
    --jq '.[] | select(.body | startswith("<!-- web-preview -->")) | .id')
  existing=${ids%%$'\n'*}
  [ -n "$existing" ] && break
  [ "$(gh api "repos/$REPO/issues/$PR/comments?per_page=100&page=$page" --jq 'length')" -lt 100 ] && break
done
if [ -n "$existing" ]; then
  gh api -X PATCH "repos/$REPO/issues/comments/$existing" -F "body=@$work/body.md" >/dev/null
else
  gh api -X POST "repos/$REPO/issues/$PR/comments" -F "body=@$work/body.md" >/dev/null
fi
