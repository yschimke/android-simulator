#!/usr/bin/env python3
"""A crash/ANR fuzz farm on `android apksim`: the experiment's script, not a product.

Runs N apksim instances of one APK in parallel, sends each a seeded stream of random input over
its control socket, and files every crash and ANR under its stack signature, with the event log
that led to it. docs/design/experiments/APKSIM_FUZZ_FARM.md has the measurements.

    python3 scripts/spikes/apksim/fuzz_farm.py app.apk --instances 4 --seconds 60 --seed 1
    python3 scripts/spikes/apksim/fuzz_farm.py app.apk --replay build/apksim-fuzz/findings/<sig>/events.txt

The control socket (`~/.apksim/run/<instance>/control.sock`: a command line in, `OK <bytes>` and
that many bytes out, on one connection) is what apksim's own `input` and `ctl` subcommands speak.
It is undocumented, so `--transport cli` sends each event through `android apksim` instead, at
about half a second an event.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import random
import re
import shutil
import socket
import subprocess
import threading
import time
from pathlib import Path

RUN_DIR = Path.home() / ".apksim" / "run"
EXITS = {0: "finished", 1: "crash", 2: "no-start", 3: "anr", 124: "timeout"}
KEYS = ["TAB", "ENTER", "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "DEL", "SPACE"]
# Frames that say nothing about which bug this is.
PLATFORM = ("android.", "androidx.", "java.", "javax.", "kotlin.", "kotlinx.", "com.android.",
            "com.droidsim.", "dalvik.", "libcore.", "sun.")


def apksim(args: list[str]) -> list[str]:
    cli = os.environ.get("ANDROID_CLI", "android")
    return [cli, "--no-metrics", "apksim", "--", *args]


def apksim_env() -> dict[str, str]:
    return {**os.environ, "ANDROID_CLI_APKSIM": "1"}


class Dead(Exception):
    """The instance stopped answering: it crashed, was killed for an ANR, or finished."""


class Socket:
    """One connection to an instance's control socket; a command is a round trip of about 1 ms."""

    def __init__(self, instance: str, timeout: float):
        self.sock = socket.socket(socket.AF_UNIX)
        self.sock.settimeout(timeout)
        self.sock.connect(str(RUN_DIR / instance / "control.sock"))
        self.reader = self.sock.makefile("rb")

    def send(self, line: str) -> bytes:
        try:
            self.sock.sendall(line.encode() + b"\n")
            head = self.reader.readline()
            if not head:
                raise Dead("closed")
            status, _, size = head.decode(errors="replace").strip().partition(" ")
            if status != "OK":  # an error is one line, with no length
                return head
            return self.reader.read(int(size or 0))
        except (OSError, ValueError) as e:
            raise Dead(str(e)) from e

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


class Cli:
    """The documented route: one `android apksim` process per command."""

    def __init__(self, instance: str, timeout: float):
        self.instance, self.timeout = instance, timeout

    def send(self, line: str) -> bytes:
        words = line.split()
        args = (["input", "--instance", self.instance, *words[1:]] if words[0] == "input"
                else ["ctl", self.instance, *words])
        try:
            run = subprocess.run(apksim(args), env=apksim_env(), capture_output=True,
                                 timeout=self.timeout + 30)
        except subprocess.TimeoutExpired as e:
            raise Dead("timeout") from e
        if run.returncode == 3:
            raise Dead("not running")
        return run.stdout

    def close(self) -> None:
        pass


def events(rng: random.Random, width: int, height: int, back: float):
    """The seeded stream of control lines: mostly taps, as `adb shell monkey` weights them."""
    while True:
        x, y = rng.randrange(width), rng.randrange(height)
        roll = rng.random()
        if roll < back:
            yield "input key BACK"
        elif roll < 0.80:
            yield f"input tap {x} {y}"
        elif roll < 0.90:
            yield f"input swipe {x} {y} {rng.randrange(width)} {rng.randrange(height)} 20"
        elif roll < 0.95:
            yield f"input key {rng.choice(KEYS)}"
        elif roll < 0.98:
            yield f"input text {rng.choice(['a', 'hello', '42', '@'])}"
        else:
            yield f"input scroll {x} {y} {rng.choice([-3, 3])}"


def signature(report: str, kind: str) -> tuple[str, str]:
    """(a file-name-safe id, a one-line title) for a crash report or an ANR's log."""
    lines = report.splitlines()
    exception = next((m.group(1) for l in lines
                      if (m := re.match(r"^([\w.$]+(?:Exception|Error|Crash))\b", l.strip()))),
                     "main thread blocked" if kind == "anr" else "no stack")
    # A report's frames start the line; the log's follow logcat's prefix.
    frames = [m.group(1) for l in lines if (m := re.search(r"(?:^|\s)at ([\w.$<>-]+)\(", l))]
    app = next((f for f in frames if not f.startswith(PLATFORM)), frames[0] if frames else "?")
    title = f"{kind}: {exception} at {app}"
    return hashlib.sha1(title.encode()).hexdigest()[:10], title


class Instance(threading.Thread):
    """One apksim instance: sessions of fuzzing, each from a fresh process and fresh app data."""

    def __init__(self, farm: "Farm", index: int):
        super().__init__(daemon=True)
        self.farm, self.index, self.name_ = farm, index, f"fuzz-{index}"
        self.sent = self.sessions = self.input_seconds = self.start_seconds = 0
        self.peak_rss_kb = 0
        self.failure: BaseException | None = None

    def launch(self, log: Path) -> tuple[subprocess.Popen, float]:
        a = self.farm.args
        cmd = apksim([str(a.apk), "--headless", "--fresh", "--instance", self.name_, "--profile",
                      a.profile, "--anr-timeout", str(a.anr_timeout), "--timeout", "86400"])
        if a.extras:
            cmd += ["--", *a.extras]
        started = time.monotonic()
        out = log.open("wb")
        proc = subprocess.Popen(cmd, env=apksim_env(), stdout=subprocess.PIPE, stderr=out)
        ready = threading.Event()

        def pump():
            for line in proc.stdout:
                out.write(line)
                if b"DROIDSIM-RUN idle" in line:
                    ready.set()
            ready.set()

        threading.Thread(target=pump, daemon=True).start()
        ready.wait(60)
        return proc, time.monotonic() - started

    def rss_kb(self) -> int:
        """The engine's resident memory: the process holding this instance's launcher.conf."""
        try:
            pids = subprocess.run(["pgrep", "-f", f"run/{self.name_}/launcher.conf"],
                                  capture_output=True, text=True).stdout.split()
            return sum(int(re.search(r"VmRSS:\s+(\d+)", Path(f"/proc/{p}/status").read_text())[1])
                       for p in pids)
        except (OSError, TypeError):
            return 0

    def run(self) -> None:
        try:
            self.fuzz()
        except BaseException as e:  # a thread's exception is otherwise lost: the farm reports it
            self.failure = e

    def fuzz(self) -> None:
        farm, a = self.farm, self.farm.args
        while not farm.done():
            session = self.sessions
            self.sessions += 1
            seed = f"{a.seed}/{self.index}/{session}"
            log = farm.out / "logs" / f"{self.name_}-{session}.log"
            proc, start = self.launch(log)
            self.start_seconds += start
            sent: list[str] = []
            if proc.poll() is None:
                self.session(seed, sent)
            self.peak_rss_kb = max(self.peak_rss_kb, self.rss_kb())
            if proc.poll() is None and not farm.done():
                # The socket went quiet but the process lives: give the ANR watchdog its time.
                try:
                    proc.wait(a.anr_timeout + 10)
                except subprocess.TimeoutExpired:
                    pass
            if proc.poll() is None:
                proc.terminate()
                proc.wait()
                continue
            kind = EXITS.get(proc.returncode, f"exit-{proc.returncode}")
            if kind == "no-start":  # not an APK, unsigned, minSdk too high: no session will start
                raise RuntimeError(f"apksim could not start the app (exit 2); see {log}")
            if kind in ("crash", "anr") or kind.startswith("exit-"):
                farm.finding(self, kind, seed, sent, log)

    def session(self, seed: str, sent: list[str]) -> None:
        farm, a = self.farm, self.farm.args
        make = Socket if a.transport == "socket" else Cli
        try:
            control = make(self.name_, a.anr_timeout + 10)
            display = json.loads(control.send("display") or b"{}")
        except (Dead, OSError, ValueError):
            return
        stream = events(random.Random(seed), display.get("width", 1080),
                        display.get("height", 2400), a.back)
        started = time.monotonic()
        try:
            for count, line in enumerate(stream):
                if farm.done() or count >= a.session_events:
                    break
                sent.append(line)
                control.send(line)
                self.sent += 1
                farm.count()
                if count % 500 == 0:
                    self.peak_rss_kb = max(self.peak_rss_kb, self.rss_kb())
                if a.throttle_ms:
                    time.sleep(a.throttle_ms / 1000)
            else:
                return
            # The session ran out with the app alive: ask it to leave, so the exit is 0.
            control.send("quit")
        except Dead:
            pass
        finally:
            self.input_seconds += time.monotonic() - started
            control.close()


class Farm:
    def __init__(self, args):
        self.args, self.out = args, args.out
        shutil.rmtree(self.out, ignore_errors=True)
        (self.out / "logs").mkdir(parents=True)
        self.lock = threading.Lock()
        self.total = 0
        self.findings: dict[str, dict] = {}
        self.started = time.monotonic()
        self.deadline = self.started + args.seconds

    def done(self) -> bool:
        return (time.monotonic() >= self.deadline or self.total >= self.args.events
                or (self.args.stop_on and any(self.args.stop_on in f["title"]
                                               for f in self.findings.values())))

    def count(self) -> None:
        with self.lock:
            self.total += 1

    def finding(self, instance: Instance, kind: str, seed: str, sent: list[str], log: Path):
        crash = RUN_DIR / instance.name_ / "last_crash.txt"
        text = log.read_text(errors="replace")
        report = crash.read_text(errors="replace") if kind == "crash" and crash.exists() else text
        if kind == "anr":  # the watchdog's dump of the main thread, from the log
            at = text.rfind("ANR in")
            report = text[at:] if at >= 0 else text[-4000:]
        sig, title = signature(report, kind)
        with self.lock:
            known = self.findings.get(sig)
            if known:
                known["count"] += 1
                if len(sent) >= known["events"]:
                    return
            where = self.out / "findings" / sig
            where.mkdir(parents=True, exist_ok=True)
            (where / "events.txt").write_text("\n".join(sent) + "\n")
            (where / "report.txt").write_text(report[:20000])
            self.findings[sig] = {
                "title": title, "kind": kind, "seed": seed, "events": len(sent),
                "count": (known["count"] if known else 1),
                "first_seconds": (known or {}).get(
                    "first_seconds", round(time.monotonic() - self.started, 2)),
                "first_total_events": (known or {}).get("first_total_events", self.total),
                "dir": str(where),
            }

    def run(self) -> dict:
        instances = [Instance(self, i) for i in range(self.args.instances)]
        for i in instances:
            i.start()
        for i in instances:
            i.join()
        failed = [f"{i.name_}: {i.failure!r}" for i in instances if i.failure]
        wall = time.monotonic() - self.started
        sent = sum(i.sent for i in instances)
        sessions = sum(i.sessions for i in instances)
        summary = {
            "instances": len(instances), "transport": self.args.transport,
            "seed": self.args.seed, "wall_seconds": round(wall, 2), "events": sent,
            "events_per_second": round(sent / wall, 1),
            "events_per_second_per_instance_while_sending": round(
                sent / max(sum(i.input_seconds for i in instances), 1e-9), 1),
            "sessions": sessions,
            "mean_start_seconds": round(sum(i.start_seconds for i in instances) / max(sessions, 1), 3),
            "peak_rss_mb_per_instance": [round(i.peak_rss_kb / 1024) for i in instances],
            "failed_instances": failed,
            "findings": sorted(self.findings.values(), key=lambda f: f["first_seconds"]),
        }
        (self.out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
        return summary


def replay(args) -> int:
    """Runs one recorded session again; exit 0 when the app fails the same way."""
    lines = args.replay.read_text().split("\n")[:-1]
    args.out.mkdir(parents=True, exist_ok=True)
    log = args.out / "replay.log"
    args.seconds = args.events = 0
    farm = argparse.Namespace(args=args, out=args.out)
    instance = Instance(farm, 99)
    proc, _ = instance.launch(log)
    make = Socket if args.transport == "socket" else Cli
    control = make(instance.name_, args.anr_timeout + 10)
    sent = 0
    try:
        for line in lines:
            control.send(line)
            sent += 1
    except Dead:
        pass
    try:
        proc.wait(args.anr_timeout + 10)
    except subprocess.TimeoutExpired:
        proc.terminate()
        proc.wait()
    kind = EXITS.get(proc.returncode, str(proc.returncode))
    crash = RUN_DIR / instance.name_ / "last_crash.txt"
    text = log.read_text(errors="replace")
    report = crash.read_text(errors="replace") if kind == "crash" and crash.exists() else text
    if kind == "anr" and "ANR in" in text:
        report = text[text.rfind("ANR in"):]
    sig, title = signature(report, kind)
    expected = args.replay.parent.name
    print(json.dumps({"sent": sent, "of": len(lines), "exit": kind, "signature": sig,
                      "title": title, "same": sig == expected}))
    return 0 if sig == expected else 1


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    p.add_argument("apk", type=Path)
    p.add_argument("--instances", type=int, default=os.cpu_count())
    p.add_argument("--seconds", type=float, default=60)
    p.add_argument("--events", type=int, default=10**12, help="stop after this many, in total")
    p.add_argument("--session-events", type=int, default=5000,
                   help="restart the app, with fresh data, after this many events")
    p.add_argument("--seed", default="0")
    p.add_argument("--profile", default="phone")
    p.add_argument("--anr-timeout", type=int, default=5)
    p.add_argument("--back", type=float, default=0.0, help="the share of events that are BACK")
    p.add_argument("--throttle-ms", type=float, default=0)
    p.add_argument("--transport", choices=["socket", "cli"], default="socket")
    p.add_argument("--stop-on", default="", help="stop when a finding's title contains this")
    p.add_argument("--out", type=Path, default=Path("build/apksim-fuzz"))
    p.add_argument("--replay", type=Path, help="a finding's events.txt to run again")
    p.add_argument("extras", nargs="*", help="after --: extras for the launch intent")
    args = p.parse_args()
    args.apk = args.apk.resolve()
    if args.replay:
        return replay(args)
    summary = Farm(args).run()
    print(json.dumps(summary, indent=2))
    return 1 if summary["failed_instances"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
