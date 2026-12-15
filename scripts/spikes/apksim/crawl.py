#!/usr/bin/env python3
"""An experiment: crawl an app with no test code, over android-simulator's control channel.

    python3 scripts/spikes/apksim/crawl.py app.apk --out build/crawl/app [--backend robolectric]

Breadth-first: fingerprint the screen by its hierarchy, tap each clickable element once, press back
(or restart the app and replay the path when back does not return), and write graph.json, one PNG a
screen and index.html, a static sitemap. See docs/design/experiments/APKSIM_CRAWLER.md.
"""

import argparse
import hashlib
import html
import json
import os
import re
import socket
import statistics
import subprocess
import threading
import time
from collections import defaultdict
from pathlib import Path

CLI = "simulator/cli/build/install/android-simulator/bin/android-simulator"
INSTANCE = f"crawl-{os.getpid()}"
SCROLL = "(scroll down)"


class Channel:
    """One app on a backend, driven by JSON lines on stdio."""

    pause = 0.0  # Between reads of a settling screen; a command here takes longer than that.

    def __init__(self, args, log):
        self.argv = {
            "apksim": [args.cli, "apksim-bridge", args.apk, "--fresh", "--headless", "--instance", INSTANCE],
            "apksim-socket": ["android", "--no-metrics", "apksim", "--", args.apk, "--fresh", "--headless",
                              "--instance", INSTANCE],
            "robolectric": [args.cli, args.apk, "--control", "stdio", "--headless"]
            + (["--java", args.java] if args.java else []),
        }[args.backend]
        self.log, self.times, self.starts, self.proc, self.next_id = log, defaultdict(list), [], None, 0
        self.start()

    def start(self):
        self.stop()
        began = time.time()
        self.proc = subprocess.Popen(
            self.argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.log, text=True
        )
        for line in self.proc.stdout:
            if line.startswith("{") and json.loads(line).get("event") == "ready":
                self.starts.append(time.time() - began)
                return
        raise SystemExit(f"the app did not start: see {self.log.name}")

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.proc.stdin.close()
            try:
                self.proc.wait(10)
            except subprocess.TimeoutExpired:
                self.proc.kill()

    def call(self, cmd, **args):
        """The command's result; None when the app has exited (the channel closed)."""
        self.next_id += 1
        began = time.time()
        try:
            self.proc.stdin.write(json.dumps({"id": self.next_id, "cmd": cmd, **args}) + "\n")
            self.proc.stdin.flush()
            for line in self.proc.stdout:
                reply = json.loads(line) if line.startswith("{") else {}
                if reply.get("id") == self.next_id:
                    self.times[cmd].append(time.time() - began)
                    return reply.get("result") if reply.get("ok") else {"error": reply.get("error")}
        except BrokenPipeError:
            pass
        return None


class Socket(Channel):
    """apksim with no bridge and no `android` launcher a command: its control socket, which is
    undocumented, spoken directly. Here to time the engine alone, not to build on."""

    pause = 0.15
    words = {"hierarchy": "dump-views", "info": "dump-views", "back": "back", "screenshot": "screenshot"}

    def start(self):
        self.stop()
        began = time.time()
        self.proc = subprocess.Popen(
            self.argv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
            env={**os.environ, "ANDROID_CLI_APKSIM": "1"},
        )
        for line in self.proc.stdout:
            self.log.write(line)
            if "DROIDSIM-RUN idle" in line:
                self.starts.append(time.time() - began)
                threading.Thread(target=lambda out=self.proc.stdout: self.log.writelines(out), daemon=True).start()
                return
        raise SystemExit(f"the app did not start: see {self.log.name}")

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.send("quit")
            try:
                self.proc.wait(5)
            except subprocess.TimeoutExpired:
                self.proc.kill()

    def send(self, line):
        """A reply is `OK <length>`, a newline, then that many bytes."""
        try:
            with socket.socket(socket.AF_UNIX) as s:
                s.settimeout(10)
                s.connect(os.path.expanduser(f"~/.apksim/run/{INSTANCE}/control.sock"))
                s.sendall(line.encode() + b"\n")
                s.shutdown(socket.SHUT_WR)
                data = b""
                while chunk := s.recv(1 << 16):
                    data += chunk
        except OSError:
            return None
        head, _, body = data.partition(b"\n")
        return body if head.startswith(b"OK") else None

    def call(self, cmd, **args):
        began = time.time()
        body = self.send(
            f"input tap {args['x']} {args['y']}" if cmd == "tap"
            else "input swipe {x1} {y1} {x2} {y2} {durationMs}".format(**args) if cmd == "swipe"
            else self.words[cmd]
        )
        self.times[cmd].append(time.time() - began)
        if body is None:
            return None
        if cmd == "screenshot":
            Path(args["path"]).write_bytes(body)
        if cmd not in ("hierarchy", "info"):
            return {}
        dump = json.loads(body)
        return {**dump["display"], "windows": dump["windows"]} if cmd == "info" else dump


def flatten(result):
    """The hierarchy's nodes on screen as one list, whichever shape the backend answers in."""
    out = []

    def walk(node):
        if isinstance(node, list):
            for child in node:
                walk(child)
        elif isinstance(node, dict):
            b = node.get("bounds")
            if b and node.get("shown") is not False:
                out.append({
                    "cls": node.get("cls") or node.get("class"),
                    "text": node.get("text"),
                    "desc": node.get("desc") or node.get("contentDescription"),
                    "resourceId": node.get("resourceId"),
                    "clickable": node.get("clickable") is True or "clickable" in node.get("flags", []),
                    "bounds": [b[k] for k in ("left", "top", "right", "bottom")] if isinstance(b, dict) else list(b),
                })
            for key in ("nodes", "children", "windows", "root"):
                walk(node.get(key))

    walk(result)
    return out


def norm(text):
    return re.sub(r"\d+", "#", text or "")[:80]


def digest(rows):
    return hashlib.sha1(json.dumps(rows).encode()).hexdigest()[:10]


class Screen:
    def __init__(self, nodes, width, height):
        self.nodes = nodes
        row = lambda n: (n["cls"], n["resourceId"], norm(n["text"]), norm(n["desc"]), n["clickable"])
        # The nodes a person could name: text, a description, an id, or something to tap. The
        # rest (layout boxes, ripples, a tab's indicator) come and go on the same screen.
        named = [row(n) for n in nodes if n["text"] or n["desc"] or n["resourceId"] or n["clickable"]]
        # Four strengths: `exact` moves with any pixel, `full` ignores bounds and digits, `fp`
        # (the identity used) also ignores unnamed nodes, `shape` ignores text too.
        self.exact = digest([(row(n), n["bounds"]) for n in nodes])
        self.full = digest([row(n) for n in nodes])
        self.fp = digest(named)
        self.shape = digest([(r[0], r[1], r[4]) for r in named])
        self.texts = [n["text"] for n in nodes if n.get("text")]
        self.targets, seen = [], defaultdict(int)
        for n in nodes:
            l, t, r, b = n["bounds"]
            if not n["clickable"] or r - l < 8 or b - t < 8:
                continue
            x, y = (l + r) // 2, (t + b) // 2
            if not (0 <= x < width and 0 <= y < height):
                continue
            inside = [
                m["text"] or m["desc"]
                for m in nodes
                if (m["text"] or m["desc"])
                and l <= m["bounds"][0] and t <= m["bounds"][1] and m["bounds"][2] <= r and m["bounds"][3] <= b
            ]
            label = " / ".join(dict.fromkeys(inside))[:60] or (n["cls"] or "?").split(".")[-1]
            seen[label] += 1
            # A target is found again by label and ordinal, so a replay survives a moved layout.
            self.targets.append({"label": label, "ordinal": seen[label] - 1, "x": x, "y": y})
        # What is below the fold is another screen, a swipe away.
        self.targets.append({"label": SCROLL, "ordinal": 0, "x": width // 2, "y": height * 3 // 4})

    def find(self, action):
        for t in self.targets:
            if (t["label"], t["ordinal"]) == (action["label"], action["ordinal"]):
                return t
        return None


class Crawler:
    def __init__(self, args):
        self.args, self.out = args, Path(args.out)
        self.out.mkdir(parents=True, exist_ok=True)
        kind = Socket if args.backend == "apksim-socket" else Channel
        self.ch = kind(args, open(self.out / "app.log", "w"))
        info = self.ch.call("info") or {}
        self.width, self.height = info.get("width", 1080), info.get("height", 2400)
        self.screens, self.edges, self.stats = {}, [], defaultdict(int)
        self.settles, self.exact, self.full = [], defaultdict(set), defaultdict(set)
        self.seen = None  # The last settled screen.

    def observe(self):
        """The screen once two reads in a row agree; None when the app is gone."""
        last = None
        for reads in range(1, 9):
            time.sleep(self.args.settle if self.args.settle is not None else self.ch.pause)
            result = self.ch.call("hierarchy", flat=True)
            if result is None or "error" in result:
                return None
            screen = Screen(flatten(result), self.width, self.height)
            if last and last.fp == screen.fp:
                self.settles.append(reads)
                self.exact[screen.fp].add(screen.exact)
                self.full[screen.fp].add(screen.full)
                self.seen = screen
                return screen
            last = screen
        self.stats["neverSettled"] += 1
        return last

    def record(self, screen, path):
        if screen.fp in self.screens:
            return False
        ident = f"s{len(self.screens)}"
        self.ch.call("screenshot", path=str((self.out / f"{ident}.png").resolve()))
        info = self.ch.call("info") or {}
        self.screens[screen.fp] = {
            "id": ident, "path": path, "shape": screen.shape, "texts": screen.texts[:12],
            "targets": screen.targets, "depth": len(path),
            "activity": info.get("activity") or [w.get("title") for w in info.get("windows", [])][-1:],
        }
        return True

    def tap(self, target):
        self.stats["actions"] += 1
        x, y = target["x"], target["y"]
        if target["label"] == SCROLL:
            return self.ch.call("swipe", x1=x, y1=y, x2=x, y2=y // 3, durationMs=300)
        return self.ch.call("tap", x=x, y=y)

    def goto(self, fp):
        """Restart the app and replay the path to a screen; False when it no longer leads there."""
        self.stats["resets"] += 1
        self.ch.start()
        screen = self.observe()
        for action in self.screens[fp]["path"]:
            target = screen and screen.find(action)
            if not target or self.tap(target) is None:
                return False
            screen = self.observe()
        return bool(screen) and screen.fp == fp

    def crawl(self):
        began = time.time()
        root = self.observe()
        self.record(root, [])
        queue, current = [root.fp], root.fp
        try:
            while queue:
                fp = queue.pop(0)
                node = self.screens[fp]
                if node["depth"] >= self.args.depth:
                    continue
                for target in node["targets"]:
                    if self.stats["actions"] >= self.args.actions:
                        queue.clear()
                        break
                    if current != fp:
                        # Back is the cheap way home; a restart and replay is the sure one.
                        # An app where it never has (one activity, no back handler) stops being asked.
                        hopeless = self.stats["backs"] >= 3 and not self.stats["backsHome"]
                        if current is not None and not hopeless and self.ch.call("back") is not None:
                            self.stats["backs"] += 1
                            after = self.observe()
                            current = after.fp if after else None
                            self.stats["backsHome"] += current == fp
                        if current != fp:
                            if not self.goto(fp):
                                self.stats["lost"] += 1
                                current = None
                                break
                            current = fp
                    action = {"label": target["label"], "ordinal": target["ordinal"]}
                    # The same screen can come back laid out differently: aim at where it is now.
                    target = self.seen.find(action) or target
                    after = None if self.tap(target) is None else self.observe()
                    if after is None:
                        self.edges.append({"from": node["id"], "action": action, "to": "exit"})
                        current = None
                        continue
                    if self.record(after, node["path"] + [action]):
                        queue.append(after.fp)
                    self.edges.append({"from": node["id"], "action": action, "to": self.screens[after.fp]["id"]})
                    current = after.fp
        except KeyboardInterrupt:
            pass  # Ctrl-C writes what was found so far.
        self.ch.stop()
        self.write(time.time() - began)

    def write(self, elapsed):
        ms = lambda xs: round(1000 * statistics.median(xs)) if xs else None
        moving = [e for e in self.edges if e["from"] != e["to"]]
        summary = {
            "backend": self.args.backend, "apk": self.args.apk, "seconds": round(elapsed, 1),
            "screens": len(self.screens), "shapes": len({s["shape"] for s in self.screens.values()}),
            "edges": len(self.edges), "movingEdges": len(moving), **self.stats,
            "secondsPerAction": round(elapsed / max(1, self.stats["actions"]), 2),
            "medianMs": {cmd: ms(xs) for cmd, xs in self.ch.times.items()},
            "startMs": ms(self.ch.starts), "starts": len(self.ch.starts),
            "readsToSettle": {str(n): self.settles.count(n) for n in sorted(set(self.settles))},
            "screensWithMovingPixels": sum(1 for v in self.exact.values() if len(v) > 1),
            "screensWithUnnamedNodeChanges": sum(1 for v in self.full.values() if len(v) > 1),
            "activities": sorted({str(s["activity"]) for s in self.screens.values()}),
        }
        graph = {"summary": summary, "screens": list(self.screens.values()), "edges": self.edges}
        (self.out / "graph.json").write_text(json.dumps(graph, indent=1))
        cards = []
        for s in self.screens.values():
            links = "".join(
                f"<li>{html.escape(e['action']['label'])} → <a href='#{e['to']}'>{e['to']}</a></li>"
                for e in self.edges if e["from"] == s["id"] and e["to"] != s["id"]
            )
            title = html.escape(" · ".join(s["texts"][:3]))
            via = html.escape(" › ".join(a["label"] for a in s["path"]) or "launch")
            cards.append(
                f"<section id='{s['id']}'><img src='{s['id']}.png' loading='lazy'><div><h2>{s['id']} "
                f"{title}</h2><p>{via}</p><ul>{links}</ul></div></section>"
            )
        (self.out / "index.html").write_text(
            "<!doctype html><meta charset='utf-8'><meta name='viewport' content='width=device-width'>"
            "<title>App sitemap</title><style>body{font:14px system-ui;margin:16px;background:#fafafa;"
            "color:#222}main{display:grid;grid-template-columns:repeat(auto-fill,minmax(300px,1fr));"
            "gap:12px}section{display:flex;gap:10px;background:#fff;border:1px solid #ddd;"
            "border-radius:8px;padding:10px}img{width:110px;align-self:start;border:1px solid #ccc}"
            "h2{font-size:14px;margin:0}pre{white-space:pre-wrap}p{color:#666;margin:4px 0}ul{margin:0;padding-left:16px}"
            "section:target{outline:2px solid #06c}</style>"
            f"<h1>{html.escape(Path(self.args.apk).name)}</h1><pre>{html.escape(json.dumps(summary))}"
            f"</pre><main>{''.join(cards)}</main>"
        )
        print(json.dumps(summary, indent=1))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("apk")
    parser.add_argument("--out", default="build/crawl")
    parser.add_argument("--backend", choices=["apksim", "apksim-socket", "robolectric"], default="apksim")
    parser.add_argument("--java", help="a JDK 21, for --backend robolectric")
    parser.add_argument("--cli", default=CLI)
    parser.add_argument("--actions", type=int, default=150, help="taps to spend")
    parser.add_argument("--settle", type=float, help="seconds between two reads of a settling screen")
    parser.add_argument("--depth", type=int, default=4, help="taps from launch to explore from")
    Crawler(parser.parse_args()).crawl()
