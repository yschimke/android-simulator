"""A stand-in for `android-simulator --control stdio`: answers the commands the client sends from a
scripted screen, so the client is tested without a JVM. The screen is FAKE_SCREEN (JSON: a list of
nodes); `fakeEmit` commands make it print events, as the simulator does unasked, and `sent` lists
the commands so far with the display each named."""

import json
import os
import sys

screen = json.loads(os.environ.get("FAKE_SCREEN", "[]"))
taps = []
bluetooth = []
sent = []


def matches(node, sel):
    for key, want in sel.items():
        if key == "text" and node.get("text") != want:
            return False
        if key == "desc" and node.get("desc") != want:
            return False
        if key == "textContains" and want not in (node.get("text") or ""):
            return False
        if key == "descContains" and want not in (node.get("desc") or ""):
            return False
    return True


def out(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


print("not json: the app's log line", flush=True)
out({"event": "ready", "info": {"package": "fake"}})
for line in sys.stdin:
    c = json.loads(line)
    name, ident = c.pop("cmd"), c.pop("id")
    c.pop("device", None)
    if name != "sent":
        sent.append({"cmd": name, "display": c.get("display")})
    if name == "quit":
        out({"id": ident, "ok": True, "result": {}})
        break
    if name == "find":
        sel = {k: v for k, v in c.items() if k != "index"}
        out({"id": ident, "ok": True, "result": {"nodes": [n for n in screen if matches(n, sel)]}})
    elif name == "hierarchy":
        out({"id": ident, "ok": True, "result": {"windows": [{"children": screen}]}})
    elif name == "tap":
        sel = {k: v for k, v in c.items() if k != "index"}
        found = [n for n in screen if matches(n, sel)]
        if not found:
            out({"id": ident, "ok": False, "error": "no node matches"})
            continue
        taps.append(found[c.get("index", 0)])
        out({"id": ident, "ok": True, "result": {"tapped": found[c.get("index", 0)]}})
    elif name == "touchpad":
        out({"id": ident, "ok": True, "result": c})
    elif name == "sent":
        out({"id": ident, "ok": True, "result": {"sent": sent}})
    elif name == "taps":
        out({"id": ident, "ok": True, "result": {"taps": taps}})
    elif name == "bluetooth":
        bluetooth.append(c)
        out({"id": ident, "ok": True, "result": {"delivered": 1, "calls": bluetooth}})
    elif name == "http":
        result = {"recording": c.get("record", False), "exchanges": [{"id": 1, "code": 200}]}
        if "exchange" in c:
            result = {"id": c["exchange"], "redacted": c.get("redact")}
        if "har" in c:
            result["har"] = c["har"]
        out({"id": ident, "ok": True, "result": result})
    elif name == "pcap":
        out({"id": ident, "ok": True, "result": {"capturing": "path" in c, **c}})
    elif name == "fakeEmit":
        for event in c["events"]:
            out(event)
        out({"id": ident, "ok": True, "result": {}})
    elif name == "argv":
        out({"id": ident, "ok": True, "result": {"argv": sys.argv[1:]}})
    elif name == "fail":
        out({"id": ident, "ok": False, "error": "it failed"})
    else:
        out({"id": ident, "ok": True, "result": {"width": 540, "height": 960}})
