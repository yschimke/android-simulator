"""A stand-in for `android-simulator --control stdio`: answers the commands the client sends from a
scripted screen, so the client is tested without a JVM. The screen is FAKE_SCREEN (JSON: a list of
nodes); `fakeEmit` commands make it print events, as the simulator does unasked, and `sent` lists
the commands so far with the display each named, and `log` every command with its arguments.
FAKE_BROWSER is the `--browser` mode the `browser` command answers as (default `none`: it fails, as
the simulator's does without a browser); FAKE_BROWSER_AVAILABLE=0 makes a device browser report
`available: false`. `screenshot` writes a one-pixel PNG at its `path`, `logcat` dumps two lines,
`http` reports `recording` once asked (or with FAKE_RECORDING=1), `exit` ends the process at once,
as a crash does, and the arguments after the script go to stderr, as the simulator logs."""

import json
import os
import sys

screen = json.loads(os.environ.get("FAKE_SCREEN", "[]"))
taps = []
bluetooth = []
sent = []
log = []
browser_mode = os.environ.get("FAKE_BROWSER", "none")
pages = []
recording = os.environ.get("FAKE_RECORDING") == "1"
# A one-pixel PNG.
PNG = bytes.fromhex(
    "89504e470d0a1a0a0000000d4948445200000001000000010806000000"
    "1f15c4890000000d49444154789c6360000002000154a24f5d0000000049454e44ae426082"
)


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
        if key == "resourceId" and node.get("resourceId") != want:
            return False
    return True


def out(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


print("not json: the app's log line", flush=True)
print("fake simulator stderr:", *sys.argv[1:], file=sys.stderr, flush=True)
out({"event": "ready", "info": {"package": "fake"}})
for line in sys.stdin:
    c = json.loads(line)
    name, ident = c.pop("cmd"), c.pop("id")
    c.pop("device", None)
    if name not in ("sent", "log"):
        sent.append({"cmd": name, "display": c.get("display")})
        log.append({"cmd": name, **c})
    if name == "quit":
        out({"id": ident, "ok": True, "result": {}})
        break
    if name == "exit":
        os._exit(3)
    if name == "screenshot":
        with open(c["path"], "wb") as f:
            f.write(PNG)
        out({"id": ident, "ok": True, "result": {"path": c["path"]}})
    elif name == "logcat":
        out({"id": ident, "ok": True, "result": {"lines": ["01-01 I Fake: one", "01-01 E Fake: two"]}})
    elif name == "find":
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
    elif name == "swipe":
        # The content scrolls with the finger.
        for node in screen:
            b = node.get("bounds")
            if b and "y1" in c:
                dy = c["y2"] - c["y1"]
                node["bounds"] = [b[0], b[1] + dy, b[2], b[3] + dy]
        out({"id": ident, "ok": True, "result": {}})
    elif name == "touchpad":
        out({"id": ident, "ok": True, "result": c})
    elif name == "log":
        out({"id": ident, "ok": True, "result": {"log": log}})
    elif name == "browser":
        if browser_mode == "none":
            out({"id": ident, "ok": False, "error": "no browser: links are handed off (a handoff event)"})
        elif browser_mode == "script" and ("url" in c or c.get("cancel")):
            answer = "closed" if c.get("cancel") else "return"
            out({"id": ident, "ok": True, "result": {"id": c.get("answer", 1), "answer": answer, "to": c.get("url")}})
        elif browser_mode == "host" and c.get("op") not in (None, "state"):
            out({"id": ident, "ok": True, "result": {"tab": c.get("tab", 1), "met": True, "value": 42}})
        else:
            result = {"mode": browser_mode}
            if browser_mode == "device":
                result["pages"] = [{"url": "http://10.0.2.2:8123/auth/authorize?x=1", "customTab": True}]
                if os.environ.get("FAKE_BROWSER_AVAILABLE") == "0":
                    result.update(available=False, error="no Chromium")
                elif c.get("start"):
                    result["available"] = True
            out({"id": ident, "ok": True, "result": result})
    elif name == "sent":
        out({"id": ident, "ok": True, "result": {"sent": sent}})
    elif name == "taps":
        out({"id": ident, "ok": True, "result": {"taps": taps}})
    elif name == "bluetooth":
        bluetooth.append(c)
        out({"id": ident, "ok": True, "result": {"delivered": 1, "calls": bluetooth}})
    elif name == "http":
        recording = c.get("record", recording)
        result = {"recording": recording, "exchanges": [{"id": 1, "code": 200}] if recording else []}
        if "exchange" in c:
            result = {"id": c["exchange"], "redacted": c.get("redact")}
        if "har" in c:
            with open(c["har"], "w") as f:
                json.dump({"log": {"entries": []}}, f)
            result["har"] = c["har"]
        if "netlog" in c:
            result["netlog"] = c["netlog"]
        for key in ("replay", "replayMiss", "ignoreQueryParams", "matchBody", "routes", "clearRoutes"):
            if key in c:
                result[key] = c[key]
        out({"id": ident, "ok": True, "result": result})
    elif name == "pcap":
        if "path" in c:
            open(c["path"], "wb").close()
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
