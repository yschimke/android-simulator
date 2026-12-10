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
    """The states in `directory`, in walk order, each as (id, title, sha256, path); [] if none."""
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
        states.append((shot["id"], shot["title"], digest, path))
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


# Rendering noise: a software renderer (Mesa's llvmpipe, under the 3D device view) can draw the
# same scene a few levels apart from one CI runner to the next. Two pictures of a state are the
# same when every frame has the same size, no pixel is more than NOISE_MAX levels off in any
# channel, and at most NOISE_SHARE of its pixels are more than NOISE_LEVELS off (a GIF's palette,
# rebuilt per frame, moves a few edge pixels further). On a silhouette or a seam a sliver under a
# pixel can land in it on one runner and miss it on the next, so up to NOISE_EDGE_PIXELS a frame
# may be further off still, where neither picture is flat around them (each one's 3x3 neighbourhood
# spans more than NOISE_LEVELS). A real change, however small to the eye, moves some pixel further
# than that: one drawn on a flat background, or more than a few pixels.
NOISE_LEVELS = 12
NOISE_MAX = 64
NOISE_SHARE = 0.0002
NOISE_EDGE_PIXELS = 8


def _frames(path):
    """`path`'s frames as RGB images (one for a PNG, each of a GIF's); None without Pillow or
    when the file is not a picture it reads."""
    try:
        from PIL import Image, ImageSequence
    except ImportError:
        return None
    try:
        with Image.open(path) as image:
            return [frame.convert("RGB") for frame in ImageSequence.Iterator(image)]
    except (OSError, ValueError):
        return None


def _timing(path):
    """`path`'s loop count and each frame's duration in milliseconds (a PNG's are None)."""
    from PIL import Image, ImageSequence

    with Image.open(path) as image:
        return image.info.get("loop"), [f.info.get("duration") for f in ImageSequence.Iterator(image)]


def same_picture(a, b):
    """Whether the pictures at paths `a` and `b` differ only by rendering noise.

    False when Pillow is missing or cannot read either, so states then compare by bytes alone."""
    frames_a, frames_b = _frames(a), _frames(b)
    if frames_a is None or frames_b is None or len(frames_a) != len(frames_b):
        return False
    # A GIF played at another pace, or looping differently, is a real change, however it draws.
    if _timing(a) != _timing(b):
        return False
    from PIL import ImageChops

    for fa, fb in zip(frames_a, frames_b):
        if fa.size != fb.size:
            return False
        # Per pixel, the largest of its three channels' differences.
        r, g, b = ImageChops.difference(fa, fb).split()
        worst = ImageChops.lighter(ImageChops.lighter(r, g), b)
        histogram = worst.histogram()
        if sum(histogram[NOISE_LEVELS + 1 :]) > NOISE_SHARE * fa.width * fa.height:
            return False
        if any(histogram[NOISE_MAX + 1 :]) and not _edge_slivers(worst, fa, fb):
            return False
    return True


def _busy(frame):
    """A mask of `frame`'s pixels whose 3x3 neighbourhood spans more than NOISE_LEVELS in some
    channel: on an edge or in texture, not on a flat fill."""
    from PIL import ImageChops, ImageFilter

    r, g, b = ImageChops.subtract(
        frame.filter(ImageFilter.MaxFilter(3)), frame.filter(ImageFilter.MinFilter(3))
    ).split()
    spread = ImageChops.lighter(ImageChops.lighter(r, g), b)
    return spread.point(lambda v: 255 if v > NOISE_LEVELS else 0)


def _edge_slivers(worst, fa, fb):
    """Whether every pixel more than NOISE_MAX off (`worst` is each pixel's largest channel
    difference) is where neither picture is flat, and there are at most NOISE_EDGE_PIXELS."""
    from PIL import ImageChops

    far = worst.point(lambda v: 255 if v > NOISE_MAX else 0)
    excused = ImageChops.multiply(ImageChops.multiply(far, _busy(fa)), _busy(fb))
    far_count = far.histogram()[255]
    return far_count <= NOISE_EDGE_PIXELS and excused.histogram()[255] == far_count


def classify(after, before):
    """Split states into changed, added, removed and unchanged ids, each in walk order.

    A state whose bytes differ but whose pictures differ only by rendering noise
    ([same_picture]) is unchanged."""
    old = {state_id: (digest, path) for state_id, _, digest, path in before}
    new = {state_id for state_id, _, _, _ in after}
    changed, added, unchanged = [], [], []
    for state_id, _, digest, path in after:
        if state_id not in old:
            added.append(state_id)
        elif old[state_id][0] != digest and not same_picture(old[state_id][1], path):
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
    after_files = {state_id: os.path.basename(path) for state_id, _, _, path in after}
    before_files = {state_id: os.path.basename(path) for state_id, _, _, path in before}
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
