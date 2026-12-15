#!/usr/bin/env python3
"""Smoke-tests the simulator: a sample APK run headless, driven over the control channel the way an
agent drives it. `--cli` is the standalone `android-simulator` binary (`:simulator-cli:installDist`),
or `compose-preview`, which runs it as `compose-preview android-simulator`.

    simulator_smoke.py --cli <android-simulator> --apk <apk> \\
        --check surface-view|host-natives|rive|gl|native-gl|unity|launch|leakcanary|debug-tools \\
        [--sdk 35] [--java <JDK 21 home>] [--out <dir>] [--expect <log text>]...

Every run checks that the control channel's stdout carries only JSON (one object a line) and that
the app reaches `ready`. Then, per sample:

  surface-view   a screenshot shows both of samples/surface-view's SurfaceViews: each half of the
                 screen holds its red, green, blue and yellow quadrants (the software surface
                 behind its window, the hardware one on top).
  host-natives   samples/host-natives logs `HostNatives: DONE n/n passed` and no `FAIL`: every
                 native library in host-natives/index.json loaded and worked.
  rive           samples/rive logs `RiveSample: DONE n/n passed` and no `FAIL`: each of its
                 RiveAnimationViews drew through the host build of librive-android and the
                 simulator's TextureView; a screenshot is kept beside the logs.
  gl             samples/gl logs `GlSample: PASS` (ten GLSurfaceView frames, no GL error) and a
                 screenshot shows its frame: the blue clear and the yellow triangle, drawn on the
                 host's OpenGL ES. `--expect llvmpipe` also requires Mesa's renderer in the log.
  native-gl      samples/native-gl, whose x86_64 libraries run on the bionic route, logs
                 `NativeGlSample: PASS` (ten frames its own thread drew through ANativeWindow and
                 EGL, then a message to the main thread through its native ALooper, as
                 GameActivity sends them) and a screenshot shows its red triangle on green; a tap
                 turns the green blue.
  leakcanary     samples/debug-tools leaks an activity, and LeakCanary finds it: it is enabled (no
                 `org.junit.Test` visible to the app), its notification's dump heap action writes
                 the heap with `Debug.dumpHprofData`, and its analysis reports the one application
                 leak through `static LeakyActivity.leaked`.
  debug-tools    samples/debug-tools' release build, which has neither LeakCanary nor a logging
                 interceptor in it, run with `--log-network basic`: its GET to a server this
                 script serves is in logcat (`NetworkInspector`), and the simulator's own leak
                 detector (`leaks` `analyze`) finds the leaked activity through
                 `static LeakyActivity.leaked`.
  unity          samples/unity's Unity player (built by .github/workflows/unity-sample.yml) logs
                 `UnitySample: PASS 60 frames`, and a screenshot shows its red square on green; a
                 tap turns the green blue.
  launch         any app (a Unity APK someone else built): it is still running a minute after
                 `ready`, and a screenshot is kept; the summary has the log's `Unity` lines.

`--expect` (repeatable) also requires its text in the log once the check passes: `--expect
"PASS compose: a GPU worker started"` for samples/rive on a host with OpenGL ES.

Exits 0 on success, 1 with the reason (and the simulator's stderr tail) otherwise. Standard
library only: the PNG is decoded here, not with Pillow.
"""

from __future__ import annotations

import argparse
import json
import os
import queue
import re
import struct
import subprocess
import sys
import threading
import time
import zlib
from pathlib import Path

READY_TIMEOUT_S = 300
DONE_TIMEOUT_S = 180
SCREENSHOT_SETTLE_S = 3


class SmokeFailure(Exception):
    pass


# --- PNG -----------------------------------------------------------------------------------------

def decode_png(data: bytes) -> tuple[int, int, list[bytes]]:
    """(width, height, rows of RGBA bytes) for an 8-bit, non-interlaced RGB or RGBA PNG."""
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("not a PNG")
    pos, idat, header = 8, b"", None
    while pos < len(data):
        (length,) = struct.unpack(">I", data[pos : pos + 4])
        kind = data[pos + 4 : pos + 8]
        body = data[pos + 8 : pos + 8 + length]
        pos += 12 + length
        if kind == b"IHDR":
            header = struct.unpack(">IIBBBBB", body)
        elif kind == b"IDAT":
            idat += body
        elif kind == b"IEND":
            break
    if header is None:
        raise ValueError("no IHDR")
    width, height, depth, color, _, _, interlace = header
    channels = {2: 3, 6: 4}.get(color)
    if depth != 8 or channels is None or interlace:
        raise ValueError(f"unsupported PNG (depth {depth}, color type {color}, interlace {interlace})")
    raw = zlib.decompress(idat)
    stride = width * channels
    rows: list[bytes] = []
    prior = bytearray(stride)
    for y in range(height):
        start = y * (stride + 1)
        kind = raw[start]
        line = bytearray(raw[start + 1 : start + 1 + stride])
        for i in range(stride):
            left = line[i - channels] if i >= channels else 0
            up = prior[i]
            upleft = prior[i - channels] if i >= channels else 0
            if kind == 1:
                line[i] = (line[i] + left) & 0xFF
            elif kind == 2:
                line[i] = (line[i] + up) & 0xFF
            elif kind == 3:
                line[i] = (line[i] + ((left + up) >> 1)) & 0xFF
            elif kind == 4:
                p = left + up - upleft
                pa, pb, pc = abs(p - left), abs(p - up), abs(p - upleft)
                predictor = left if pa <= pb and pa <= pc else up if pb <= pc else upleft
                line[i] = (line[i] + predictor) & 0xFF
        prior = line
        if channels == 3:
            rgba = bytearray()
            for i in range(0, stride, 3):
                rgba += line[i : i + 3] + b"\xff"
            line = rgba
        rows.append(bytes(line))
    return width, height, rows


COLORS = {
    "red": (255, 0, 0),
    "green": (0, 255, 0),
    "blue": (0, 0, 255),
    "yellow": (255, 255, 0),
}


def color_counts(rows: list[bytes], top: int, bottom: int) -> dict[str, int]:
    """How many pixels in rows [top, bottom) are each of [COLORS], within a small tolerance."""
    counts = dict.fromkeys(COLORS, 0)
    for y in range(top, bottom):
        row = rows[y]
        for x in range(0, len(row), 4):
            r, g, b = row[x], row[x + 1], row[x + 2]
            for name, (cr, cg, cb) in COLORS.items():
                if abs(r - cr) < 24 and abs(g - cg) < 24 and abs(b - cb) < 24:
                    counts[name] += 1
                    break
    return counts


# --- The simulator -------------------------------------------------------------------------------

class Simulator:
    """`compose-preview android-simulator … --control stdio`, its stdout read as protocol lines."""

    def __init__(self, command: list[str], stderr_path: Path, env: dict[str, str]):
        self.stderr_path = stderr_path
        self.stderr = open(stderr_path, "w", encoding="utf-8")
        self.process = subprocess.Popen(
            command,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=self.stderr,
            text=True,
            encoding="utf-8",
            env=env,
        )
        self.lines: "queue.Queue[dict | None]" = queue.Queue()
        self.not_json: list[str] = []
        threading.Thread(target=self._read, daemon=True).start()
        self.next_id = 1

    def _read(self) -> None:
        assert self.process.stdout is not None
        for line in self.process.stdout:
            line = line.rstrip("\n")
            if not line:
                continue
            try:
                obj = json.loads(line)
            except json.JSONDecodeError:
                obj = None
            if not isinstance(obj, dict):
                self.not_json.append(line)
                continue
            self.lines.put(obj)
        self.lines.put(None)

    def wait_for(self, predicate, timeout: float, what: str) -> dict:
        deadline = time.monotonic() + timeout
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise SmokeFailure(f"timed out after {timeout:.0f}s waiting for {what}")
            try:
                obj = self.lines.get(timeout=remaining)
            except queue.Empty:
                continue
            if obj is None:
                raise SmokeFailure(f"the simulator ended before {what} (exit {self.process.wait()})")
            if obj.get("event") == "error":
                raise SmokeFailure(f"the simulator reported an error: {json.dumps(obj)}")
            if predicate(obj):
                return obj

    def command(self, cmd: str, timeout: float = 120, **fields) -> dict:
        request_id = self.next_id
        self.next_id += 1
        assert self.process.stdin is not None
        self.process.stdin.write(json.dumps({"id": request_id, "cmd": cmd, **fields}) + "\n")
        self.process.stdin.flush()
        # Events carry fields of their own (a notification's `id`): only a reply has no `event`.
        reply = self.wait_for(
            lambda o: "event" not in o and o.get("id") == request_id,
            timeout,
            f"the reply to {cmd}",
        )
        if not reply.get("ok"):
            raise SmokeFailure(f"{cmd} failed: {reply.get('error')}")
        return reply.get("result") or {}

    def log(self) -> str:
        if not self.stderr.closed:
            self.stderr.flush()
        return self.stderr_path.read_text(encoding="utf-8", errors="replace")

    def close(self) -> int:
        try:
            if self.process.stdin:
                self.process.stdin.close()
        except OSError:
            pass
        try:
            return self.process.wait(timeout=60)
        except subprocess.TimeoutExpired:
            self.process.kill()
            return self.process.wait()
        finally:
            self.stderr.close()


# --- Checks --------------------------------------------------------------------------------------

def check_surface_view(sim: Simulator, out: Path) -> str:
    time.sleep(SCREENSHOT_SETTLE_S)
    shot = out / "surface-view.png"
    sim.command("screenshot", path=str(shot))
    width, height, rows = decode_png(shot.read_bytes())
    halves = {
        "top (software lockCanvas, behind its window)": color_counts(rows, 0, height // 2),
        "bottom (hardware canvas, setZOrderOnTop)": color_counts(rows, height // 2, height),
    }
    # Each quadrant of a 540x480 surface is ~65k pixels; a tenth of that is unmistakable.
    floor = width * height // 80
    for half, counts in halves.items():
        missing = [name for name, count in counts.items() if count < floor]
        if missing:
            raise SmokeFailure(
                f"the {half} SurfaceView is missing {', '.join(missing)} "
                f"(pixels per colour: {counts}, need {floor}); see {shot}"
            )
    return f"both SurfaceViews composited ({width}x{height}); {halves}"


def wait_for_done(sim: Simulator, tag: str) -> str:
    """Waits for `<tag>: DONE n/n passed` in the log, with no `<tag>: FAIL`; the PASS lines."""
    done_line = re.compile(re.escape(tag) + r": DONE (\d+)/(\d+) passed")
    deadline = time.monotonic() + DONE_TIMEOUT_S
    while time.monotonic() < deadline:
        log = sim.log()
        done = done_line.search(log)
        if done:
            failures = [line for line in log.splitlines() if f"{tag}: FAIL" in line]
            passes = [line for line in log.splitlines() if f"{tag}: PASS" in line]
            passed, total = int(done.group(1)), int(done.group(2))
            if failures or passed != total:
                raise SmokeFailure(f"{passed}/{total} {tag} checks passed:\n" + "\n".join(failures))
            return f"{passed}/{total} {tag} checks passed:\n" + "\n".join(passes)
        if sim.process.poll() is not None:
            raise SmokeFailure(f"the simulator ended before {tag}: DONE (exit {sim.process.returncode})")
        time.sleep(1)
    raise SmokeFailure(f"no `{tag}: DONE` within {DONE_TIMEOUT_S}s")


def check_host_natives(sim: Simulator, out: Path) -> str:
    return wait_for_done(sim, "HostNatives")


def check_rive(sim: Simulator, out: Path) -> str:
    summary = wait_for_done(sim, "RiveSample")
    # Kept as evidence: the three files as Rive's Canvas renderer drew them.
    shot = out / "rive.png"
    sim.command("screenshot", path=str(shot))
    return f"{summary}\nscreenshot: {shot}"


def check_gl(sim: Simulator, out: Path) -> str:
    deadline = time.monotonic() + DONE_TIMEOUT_S
    while time.monotonic() < deadline:
        log = sim.log()
        failures = [line for line in log.splitlines() if "GlSample: FAIL" in line]
        if failures:
            raise SmokeFailure("samples/gl failed:\n" + "\n".join(failures))
        if "GlSample: PASS" in log:
            break
        if sim.process.poll() is not None:
            raise SmokeFailure(f"the simulator ended before GlSample: PASS (exit {sim.process.returncode})")
        time.sleep(1)
    else:
        raise SmokeFailure(f"no `GlSample: PASS` within {DONE_TIMEOUT_S}s")
    time.sleep(SCREENSHOT_SETTLE_S)
    shot = out / "gl.png"
    sim.command("screenshot", path=str(shot))
    width, height, rows = decode_png(shot.read_bytes())
    counts = color_counts(rows, 0, height)
    # The triangle is 0.15 of the GLSurfaceView, the blue the rest: each well over a twentieth.
    floor = width * height // 20
    missing = [name for name in ("blue", "yellow") if counts[name] < floor]
    if missing:
        raise SmokeFailure(
            f"the GLSurfaceView's frame is missing {', '.join(missing)} "
            f"(pixels per colour: {counts}, need {floor}); see {shot}"
        )
    renderer = next((line for line in sim.log().splitlines() if "GlSample: renderer" in line), "")
    return f"the GLSurfaceView drew ({width}x{height}); {counts}\n{renderer.strip()}\nscreenshot: {shot}"


def wait_for_log(sim: Simulator, passed: str, failed: str, timeout: float = DONE_TIMEOUT_S) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        log = sim.log()
        failures = [line for line in log.splitlines() if failed in line]
        if failures:
            raise SmokeFailure("\n".join(failures))
        if passed in log:
            return
        if sim.process.poll() is not None:
            raise SmokeFailure(f"the simulator ended before {passed} (exit {sim.process.returncode})")
        time.sleep(1)
    raise SmokeFailure(f"no `{passed}` within {timeout:.0f}s")


def check_native_gl(sim: Simulator, out: Path) -> str:
    wait_for_log(sim, "NativeGlSample: PASS 10 frames", "NativeGlSample: FAIL")
    # GameActivity's way to the main thread: a pipe on its native looper, serviced by Java's.
    wait_for_log(sim, "NativeGlSample: PASS main looper", "NativeGlSample: FAIL")
    # A native mixer's output: AudioManager's properties, then an AAudio stream that keeps time.
    wait_for_log(sim, "NativeGlSample: PASS audio output", "NativeGlSample: FAIL")
    wait_for_log(sim, "NativeGlSample: PASS audio: AAudio", "NativeGlSample: FAIL")
    time.sleep(SCREENSHOT_SETTLE_S)
    shot = out / "native-gl.png"
    sim.command("screenshot", path=str(shot))
    width, height, rows = decode_png(shot.read_bytes())
    counts = color_counts(rows, 0, height)
    floor = width * height // 20
    missing = [name for name in ("green", "red") if counts[name] < floor]
    if missing:
        raise SmokeFailure(
            f"the engine's frame is missing {', '.join(missing)} "
            f"(pixels per colour: {counts}, need {floor}); see {shot}"
        )
    # Touches reach the engine, and its next frames reach the screen.
    sim.command("tap", x=width // 2, y=height // 5)
    deadline = time.monotonic() + 30
    tapped = out / "native-gl-tapped.png"
    while True:
        time.sleep(1)
        sim.command("screenshot", path=str(tapped))
        _, _, tapped_rows = decode_png(tapped.read_bytes())
        after = color_counts(tapped_rows, 0, height)
        if after["blue"] >= floor and after["red"] >= floor:
            break
        if time.monotonic() > deadline:
            raise SmokeFailure(f"a tap did not turn the engine's frame blue ({after}); see {tapped}")
    renderer = next(
        (line for line in sim.log().splitlines() if "NativeGlSample: renderer" in line), ""
    )
    return (
        f"the engine drew ({width}x{height}); {counts}, then after a tap {after}\n"
        f"{renderer.strip()}\nscreenshots: {shot}, {tapped}"
    )


def check_unity(sim: Simulator, out: Path) -> str:
    # IL2CPP's start and Unity's first frames on llvmpipe are slower than the samples' own.
    wait_for_log(sim, "UnitySample: PASS", "UnitySample: FAIL", timeout=600)
    time.sleep(SCREENSHOT_SETTLE_S)
    shot = out / "unity.png"
    sim.command("screenshot", path=str(shot))
    width, height, rows = decode_png(shot.read_bytes())
    counts = color_counts(rows, 0, height)
    floor = width * height // 20
    missing = [name for name in ("green", "red") if counts[name] < floor]
    if missing:
        raise SmokeFailure(
            f"the player's frame is missing {', '.join(missing)} "
            f"(pixels per colour: {counts}, need {floor}); see {shot}"
        )
    # Outside the red square: Unity's input reaches the script, and its next frames the screen.
    sim.command("tap", x=width // 2, y=height // 8)
    wait_for_log(sim, "UnitySample: touched", "UnitySample: FAIL", timeout=60)
    deadline = time.monotonic() + 30
    tapped = out / "unity-tapped.png"
    while True:
        time.sleep(1)
        sim.command("screenshot", path=str(tapped))
        _, _, tapped_rows = decode_png(tapped.read_bytes())
        after = color_counts(tapped_rows, 0, height)
        if after["blue"] >= floor and after["red"] >= floor:
            break
        if time.monotonic() > deadline:
            raise SmokeFailure(f"a tap did not turn the player's frame blue ({after}); see {tapped}")
    lines = sim.log().splitlines()
    renderer = next((line for line in lines if "UnitySample: renderer" in line), "")
    passed = next((line for line in lines if "UnitySample: PASS" in line), "")
    return (
        f"the player drew ({width}x{height}); {counts}, then after a tap {after}\n"
        f"{passed.strip()}\n{renderer.strip()}\nscreenshots: {shot}, {tapped}"
    )


def check_launch(sim: Simulator, out: Path) -> str:
    time.sleep(60)
    if sim.process.poll() is not None:
        raise SmokeFailure(f"the app's process ended within a minute (exit {sim.process.returncode})")
    shot = out / "launch.png"
    sim.command("screenshot", path=str(shot))
    width, height, rows = decode_png(shot.read_bytes())
    # How much of the screen is not one colour: 0 for a blank (or black) window.
    first = rows[height // 2][0:4]
    drawn = sum(
        1 for y in range(0, height, 8) for x in range(0, width * 4, 32) if rows[y][x : x + 4] != first
    )
    unity = [line.strip() for line in sim.log().splitlines() if "/Unity" in line or "Unity:" in line]
    return (
        f"still running after a minute; the screenshot ({width}x{height}) differs from its "
        f"middle-left pixel at {drawn} sampled points\n"
        + "\n".join(unity[:40])
        + f"\nscreenshot: {shot}"
    )


def check_leakcanary(sim: Simulator, out: Path) -> str:
    wait_for_log(
        sim,
        "LeakCanary is running and ready to detect memory leaks",
        "test class org.junit.Test was found in classpath",
    )
    sim.command("permissions", grant=["android.permission.POST_NOTIFICATIONS"])
    sim.command("tap", text="LEAK")
    # Below its threshold of 5 while the app is visible, LeakCanary asks before dumping: its
    # notification's tap is the dump heap action.
    deadline = time.monotonic() + DONE_TIMEOUT_S
    retained = None
    while retained is None:
        if time.monotonic() > deadline:
            raise SmokeFailure(f"no LeakCanary retained-objects notification within {DONE_TIMEOUT_S}s")
        for n in sim.command("notifications").get("notifications", []):
            if "retained object" in (n.get("title") or ""):
                retained = n
        time.sleep(1)
    sim.command("notification", key=retained["key"], op="tap")
    wait_for_log(sim, "HEAP ANALYSIS RESULT", "LeakCanary: Heap dump failed")
    wait_for_log(sim, "METADATA", "HEAP ANALYSIS FAILED")
    log = sim.log()
    analysis = log[log.rindex("HEAP ANALYSIS RESULT") :]
    for expected in ("1 APPLICATION LEAKS", "static LeakyActivity.leaked", "LeakyActivity instance"):
        if expected not in analysis:
            raise SmokeFailure(f"LeakCanary's analysis lacks {expected!r}:\n{analysis[:3000]}")
    shot = out / "leakcanary.png"
    sim.command("screenshot", path=str(shot))
    return "LeakCanary found the leak:\n" + analysis[: analysis.index("0 LIBRARY LEAKS")] + f"screenshot: {shot}"


def check_debug_tools(sim: Simulator, out: Path) -> str:
    import http.server

    class Hello(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            body = b'{"hello":"debug-tools"}'
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    # samples/debug-tools' default URL.
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 8765), Hello)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        sim.command("tap", text="GET")
        wait_for_log(sim, "<-- 200 OK http://127.0.0.1:8765/hello", "<-- HTTP FAILED", timeout=60)
    finally:
        server.shutdown()
    sim.command("tap", text="LEAK")
    # Waits until the activity has had its five seconds to go, then dumps and analyses.
    result = sim.command("leaks", timeout=DONE_TIMEOUT_S, op="analyze", wait=True)
    leaks = result.get("applicationLeaks") or []
    if result.get("error") or len(leaks) != 1:
        raise SmokeFailure(f"the leak detector did not find the one leak: {json.dumps(result)[:3000]}")
    trace = leaks[0].get("trace", "")
    for expected in ("static LeakyActivity.leaked", "LeakyActivity instance"):
        if expected not in trace:
            raise SmokeFailure(f"the leak trace lacks {expected!r}:\n{trace}")
    wait_for_log(sim, "APPLICATION LEAK LeakyActivity.leaked", "Leak analysis failed", timeout=30)
    return (
        f"NetworkInspector logged the GET; the leak detector found {leaks[0].get('shortDescription')}"
        f" (dump {result.get('dumpMillis')} ms, analysis {result.get('analysisMillis')} ms):\n{trace}"
    )


def check_anr(sim: Simulator, out: Path) -> str:
    """samples/fuzz-target: a tap answers without the settle, and its ANR button is reported.

    The button's handler sleeps for a minute on the main thread. The simulator runs with
    `--anr-timeout 2` (CHECK_ARGS), so the `error` event (`kind: anr`) is due two seconds later,
    with the main thread's stack; when the handler returns, the app answers again.
    """
    started = time.monotonic()
    for _ in range(20):
        sim.command("tap", text="B0", settleMs=0)
    per_tap_ms = (time.monotonic() - started) * 1000 / 20
    # The default settle is 250 ms a tap: without it, twenty taps take far less than that each.
    if per_tap_ms > 200:
        raise SmokeFailure(f"a tap with settleMs 0 took {per_tap_ms:.0f} ms")
    sim.command("tap", text="ANR", settleMs=0)
    tapped = time.monotonic()
    anr = None
    while anr is None:
        remaining = tapped + 30 - time.monotonic()
        if remaining <= 0:
            raise SmokeFailure("no ANR was reported within 30 s of the tap")
        try:
            event = sim.lines.get(timeout=remaining)
        except queue.Empty:
            continue
        if event is None:
            raise SmokeFailure(f"the simulator ended before the ANR (exit {sim.process.wait()})")
        if event.get("event") == "error":
            if event.get("kind") != "anr":
                raise SmokeFailure(f"an error that is not the ANR: {json.dumps(event)}")
            anr = event
    after_s = time.monotonic() - tapped
    stack = anr.get("stack") or []
    if "MainActivity.onTap" not in anr.get("frame", ""):
        raise SmokeFailure(f"the ANR does not name the app's frame: {json.dumps(anr)}")
    if not any("Thread.sleep" in frame for frame in stack):
        raise SmokeFailure(f"the ANR's stack is not the main thread's: {json.dumps(anr)}")
    if not 1.5 <= after_s <= 10:
        raise SmokeFailure(f"the ANR came {after_s:.1f} s after the tap; the threshold is 2 s")
    if "ANR in ee.schimke.composeai.samples.fuzztarget" not in sim.log():
        raise SmokeFailure("the log does not say `ANR in <package>`")
    # The handler returns after a minute, and the app is back.
    sim.command("ping", timeout=90)
    errors = sim.command("errors")
    listed = [e for e in errors.get("errors", []) if e.get("area") == "anr"]
    if not listed:
        raise SmokeFailure(f"the errors report does not list the ANR: {json.dumps(errors)[:600]}")
    return (
        f"a tap with settleMs 0 answers in {per_tap_ms:.0f} ms; the ANR was reported "
        f"{after_s:.1f} s after the tap, in {anr.get('frame')}, with {len(stack)} frames"
    )


CHECKS = {
    "surface-view": check_surface_view,
    "host-natives": check_host_natives,
    "rive": check_rive,
    "gl": check_gl,
    "native-gl": check_native_gl,
    "unity": check_unity,
    "launch": check_launch,
    "leakcanary": check_leakcanary,
    "debug-tools": check_debug_tools,
    "anr": check_anr,
}

# Options a check's run needs on the simulator's command line.
CHECK_ARGS = {
    "debug-tools": ["--log-network", "basic"],
    "anr": ["--anr-timeout", "2"],
}


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--cli", required=True, help="the compose-preview launcher")
    ap.add_argument("--apk", required=True)
    ap.add_argument("--check", required=True, choices=sorted(CHECKS))
    ap.add_argument("--sdk", default="35")
    ap.add_argument("--java", help="a JDK 21+ home for the simulator")
    ap.add_argument("--out", default="build/simulator-smoke")
    ap.add_argument("--expect", action="append", default=[], help="text the log must contain")
    args = ap.parse_args()

    out = Path(args.out).absolute()
    out.mkdir(parents=True, exist_ok=True)
    # The standalone binary takes the APK first; compose-preview needs its subcommand.
    subcommand = [] if Path(args.cli).name == "android-simulator" else ["android-simulator"]
    command = [args.cli, *subcommand, args.apk, "--headless", "--control", "stdio", "--sdk", args.sdk]
    command += CHECK_ARGS.get(args.check, [])
    # Extra options for the simulator's JVM, to debug a run (SMOKE_JVM_OPTS="-Xcheck:jni").
    command += [f"--jvm-opt={o}" for o in os.environ.get("SMOKE_JVM_OPTS", "").split()]
    if args.java:
        command += ["--java", args.java]
    print("$ " + " ".join(command), flush=True)
    stderr_path = out / f"{args.check}.stderr.log"
    sim = Simulator(command, stderr_path, dict(os.environ))
    try:
        ready = sim.wait_for(lambda o: o.get("event") == "ready", READY_TIMEOUT_S, "ready")
        print(f"ready: {ready.get('activity')} (startup {ready.get('startup', {}).get('totalMs')} ms)")
        summary = CHECKS[args.check](sim, out)
        log = sim.log()
        missing = [text for text in args.expect if text not in log]
        if missing:
            raise SmokeFailure("the log lacks: " + "; ".join(missing))
    except SmokeFailure as failure:
        sim.close()
        tail = "\n".join(sim.log().splitlines()[-60:])
        print(f"::error::simulator smoke ({args.check}): {failure}", flush=True)
        print(f"--- simulator stderr (last 60 lines of {stderr_path}) ---\n{tail}")
        return 1
    exit_code = sim.close()
    if sim.not_json:
        print(f"::error::simulator smoke ({args.check}): the control channel's stdout carried "
              f"{len(sim.not_json)} line(s) that are not JSON, e.g. {sim.not_json[0]!r}")
        return 1
    if exit_code != 0:
        # Closing stdin ends the simulator cleanly (exit 0); anything else is a crash on the way
        # out, or a hang that close() had to kill.
        tail = "\n".join(sim.log().splitlines()[-60:])
        print(f"::error::simulator smoke ({args.check}): the checks passed, but the simulator "
              f"exited {exit_code} when stdin closed, not 0")
        print(f"--- simulator stderr (last 60 lines of {stderr_path}) ---\n{tail}")
        return 1
    print(summary)
    print(f"ok: {args.check}; the simulator exited 0 when stdin closed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
