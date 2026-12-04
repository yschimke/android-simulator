#!/usr/bin/env python3
"""The UI previews' pull request comment: which states a PR changes, before and after.

`:simulator-service:webPreviews` (the pages) and `:simulator-cli:desktopPreviews` (the desktop
windows) each write a PNG per state and an `index.json` naming them, in the order they reach them;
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


def load(directory):
    """The states in `directory`, in walk order, each as (id, title, sha256); [] if none."""
    index = os.path.join(directory, "index.json") if directory else None
    if not index or not os.path.isfile(index):
        return []
    with open(index, encoding="utf-8") as f:
        shots = json.load(f)
    states = []
    for shot in shots:
        path = os.path.join(directory, shot["id"] + ".png")
        if not os.path.isfile(path):
            continue
        with open(path, "rb") as f:
            digest = hashlib.sha256(f.read()).hexdigest()
        states.append((shot["id"], shot["title"], digest))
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
                shutil.copyfile(os.path.join(source, shot["id"] + ".png"), os.path.join(out, shot["id"] + ".png"))
                shots.append({"id": shot["id"], "title": shot["title"]})
    with open(os.path.join(out, "index.json"), "w", encoding="utf-8") as f:
        json.dump(shots, f, indent=2)
        f.write("\n")
    return shots


def classify(after, before):
    """Split states into changed, added, removed and unchanged ids, each in walk order."""
    old = {state_id: digest for state_id, _, digest in before}
    new = {state_id for state_id, _, _ in after}
    changed, added, unchanged = [], [], []
    for state_id, _, digest in after:
        if state_id not in old:
            added.append(state_id)
        elif old[state_id] != digest:
            changed.append(state_id)
        else:
            unchanged.append(state_id)
    removed = [state_id for state_id, _, _ in before if state_id not in new]
    return changed, added, removed, unchanged


def _img(url, title, width):
    return '<img src="%s" alt="%s" width="%d">' % (url, title.replace('"', "&quot;"), width)


def comment(after, before, after_url, before_url, head):
    """The comment's markdown. `after_url` and `before_url` are bases a state's `<id>.png` joins."""
    changed, added, removed, unchanged = classify(after, before)
    titles = {state_id: title for state_id, title, _ in before + after}
    a = lambda state_id: "%s/%s.png" % (after_url.rstrip("/"), state_id)
    b = lambda state_id: "%s/%s.png" % (before_url.rstrip("/"), state_id)
    lines = [MARKER, "## UI previews", ""]
    if not after:
        lines.append("No pages were rendered.")
        return "\n".join(lines) + "\n"
    if not before:
        summary = "No baseline from `main` yet: every state is new."
    elif not (changed or added or removed):
        summary = "No visual changes to the pages or windows."
    else:
        parts = []
        for count, word in ((len(changed), "changed"), (len(added), "new"), (len(removed), "removed")):
            if count:
                parts.append("%d %s" % (count, word))
        summary = ", ".join(parts) + "."
    lines += [
        "%s %d of %d states unchanged. Rendered at `%s` on the fake runtime"
        " (`:simulator-service:webPreviews`, `:simulator-cli:desktopPreviews`)." % (summary, len(unchanged), len(after), head[:7]),
        "",
    ]
    if changed:
        lines += ["### Changed", ""]
        for state_id in changed:
            lines += [
                "**%s** (`%s`)" % (titles[state_id], state_id),
                "",
                "| Before | After |",
                "| --- | --- |",
                "| %s | %s |" % (_img(b(state_id), "before", 420), _img(a(state_id), "after", 420)),
                "",
            ]
    if added and before:
        lines += ["### New", ""]
        for state_id in added:
            lines += ["**%s** (`%s`)" % (titles[state_id], state_id), "", _img(a(state_id), titles[state_id], 560), ""]
    if removed:
        lines += ["### Removed", ""]
        lines += ["- %s (`%s`)" % (titles[state_id], state_id) for state_id in removed]
        lines.append("")
    # Every state as this PR draws it, so a review sees the pages whatever changed.
    lines += ["<details%s><summary>All %d states</summary>" % ("" if before else " open", len(after)), ""]
    for state_id, title, _ in after:
        lines += ["**%s** (`%s`)" % (title, state_id), "", _img(a(state_id), title, 560), ""]
    lines += ["</details>", ""]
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
