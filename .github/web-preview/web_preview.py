#!/usr/bin/env python3
"""The UI previews' pull request comment: which states a PR changes, before and after.

`:simulator-service:webPreviews` (the pages) and `:simulator-cli:desktopPreviews` (the desktop
windows) each write a PNG per state (or a GIF, for one that moves: GitHub plays it inline) and an
`index.json` naming them, in the order they reach them;
`merge` puts them together. `comment` compares a PR's renders with `main`'s (by content hash: each
run draws the same pixels) and writes the comment `.github/workflows/web-preview.yml` posts.

    web_preview.py merge --out DIR SRC...
    web_preview.py comment --after DIR --before DIR --after-url URL --before-url URL \
        --head SHA --out FILE
"""

import argparse
import hashlib
import json
import os
import shutil
import sys

MARKER = "<!-- web-preview -->"
EXTENSIONS = (".png", ".gif")


def picture(directory, state_id):
    """The file `state_id` is drawn in under `directory`: its PNG, or else its GIF; None if neither."""
    for extension in EXTENSIONS:
        path = os.path.join(directory, state_id + extension)
        if os.path.isfile(path):
            return path
    return None


def load(directory):
    """The states in `directory`, in walk order, each as (id, title, sha256, file name); [] if none."""
    index = os.path.join(directory, "index.json") if directory else None
    if not index or not os.path.isfile(index):
        return []
    with open(index, encoding="utf-8") as f:
        shots = json.load(f)
    states = []
    for shot in shots:
        path = picture(directory, shot["id"])
        if path is None:
            continue
        with open(path, "rb") as f:
            digest = hashlib.sha256(f.read()).hexdigest()
        states.append((shot["id"], shot["title"], digest, os.path.basename(path)))
    return states


def merge(out, sources):
    """Copy each source's states into `out`, one `index.json` in source order. Ids must not repeat."""
    os.makedirs(out, exist_ok=True)
    shots, seen = [], set()
    for source in sources:
        with open(os.path.join(source, "index.json"), encoding="utf-8") as f:
            for shot in json.load(f):
                if shot["id"] in seen:
                    raise ValueError("state %s is in more than one source" % shot["id"])
                seen.add(shot["id"])
                path = picture(source, shot["id"])
                shutil.copyfile(path, os.path.join(out, os.path.basename(path)))
                shots.append({"id": shot["id"], "title": shot["title"]})
    with open(os.path.join(out, "index.json"), "w", encoding="utf-8") as f:
        json.dump(shots, f, indent=2)
        f.write("\n")
    return shots


def classify(after, before):
    """Split states into changed, added, removed and unchanged ids, each in walk order."""
    old = {state_id: digest for state_id, _, digest, _ in before}
    new = {state_id for state_id, _, _, _ in after}
    changed, added, unchanged = [], [], []
    for state_id, _, digest, _ in after:
        if state_id not in old:
            added.append(state_id)
        elif old[state_id] != digest:
            changed.append(state_id)
        else:
            unchanged.append(state_id)
    removed = [state_id for state_id, _, _, _ in before if state_id not in new]
    return changed, added, removed, unchanged


def _img(url, title, width):
    return '<img src="%s" alt="%s" width="%d">' % (url, title.replace('"', "&quot;"), width)


def comment(after, before, after_url, before_url, head):
    """The comment's markdown: only the states this PR changes, as the `@Preview` diff shows them.

    `after_url` and `before_url` are bases a state's file (`<id>.png` or `<id>.gif`) joins.
    """
    changed, added, removed, unchanged = classify(after, before)
    titles = {state_id: title for state_id, title, _, _ in before + after}
    after_files = {state_id: name for state_id, _, _, name in after}
    before_files = {state_id: name for state_id, _, _, name in before}
    a = lambda state_id: "%s/%s" % (after_url.rstrip("/"), after_files[state_id])
    b = lambda state_id: "%s/%s" % (before_url.rstrip("/"), before_files[state_id])
    name = lambda state_id: "**%s** (`%s`)" % (titles[state_id], state_id)
    lines = [MARKER, "## UI Changes", ""]
    footer = "_Rendered at `%s` on the fake runtime (`:simulator-service:webPreviews`, `:simulator-cli:desktopPreviews`)._" % head[:7]
    if not after:
        return "\n".join(lines + ["No pages or windows were rendered.", "", footer, ""])
    if not before:
        # Nothing to compare with until main records its renders: name the states, show none.
        lines += ["No baseline from `main` yet, so nothing to compare. %d state(s) rendered:" % len(after), ""]
        lines += ["- %s" % name(state_id) for state_id, _, _, _ in after]
        return "\n".join(lines + ["", footer, ""])
    if not (changed or added or removed):
        lines += ["No visual changes detected.", ""]
    for state_id in changed:
        lines += [
            "### %s" % name(state_id),
            "",
            "| Before | After |",
            "| --- | --- |",
            "| %s | %s |" % (_img(b(state_id), "before", 420), _img(a(state_id), "after", 420)),
            "",
        ]
    for state_id in added:
        lines += ["### %s (new)" % name(state_id), "", _img(a(state_id), titles[state_id], 420), ""]
    if removed:
        lines += ["### Removed", ""]
        lines += ["- %s" % name(state_id) for state_id in removed]
        lines.append("")
    lines += ["_%d state(s) unchanged._" % len(unchanged), "", footer, ""]
    return "\n".join(lines)


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)
    m = sub.add_parser("merge", help="put several renders directories together")
    m.add_argument("--out", required=True)
    m.add_argument("sources", nargs="+")
    c = sub.add_parser("comment", help="write the PR comment")
    c.add_argument("--after", required=True, help="this PR's renders")
    c.add_argument("--before", default="", help="main's renders; absent before the first baseline")
    c.add_argument("--after-url", required=True)
    c.add_argument("--before-url", default="")
    c.add_argument("--head", required=True, help="the commit rendered")
    c.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    if args.command == "merge":
        print("merged %d states" % len(merge(args.out, args.sources)))
        return 0
    body = comment(load(args.after), load(args.before), args.after_url, args.before_url, args.head)
    with open(args.out, "w", encoding="utf-8") as f:
        f.write(body)
    changed, added, removed, unchanged = classify(load(args.after), load(args.before))
    print("changed=%d new=%d removed=%d unchanged=%d" % (len(changed), len(added), len(removed), len(unchanged)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
