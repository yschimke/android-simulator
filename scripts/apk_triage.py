#!/usr/bin/env python3
"""What is wrong with this APK on the simulator? One run, one report.

Runs an APK headless for a while and writes a report a fix can start from (`report.md`, and
`report.json` for a script):

- whether it started, and how long it took;
- whether it crashed or exited;
- what the screen did: screenshots at set times, with how much of each is drawn (not the
  background colour) and how much changed since the previous one, so that a blank screen, a frozen
  one and an animating one read differently;
- the run's error report (the `errors` command, docs/design/SIMULATOR_ERRORS.md): what the
  simulator refused the app, the hosts it could not reach, and the app's own error logs;
- the system-service calls nothing answered (the `serviceStubs` command): the methods the app
  reached that an empty proxy answered with a default, most called first.

The whole simulator log is kept beside it (`log.txt`). Shared preferences can be set before the
measured run (`--pref`), which restarts the app with its data kept: a consent flag or a
first-run flag that the app would otherwise stop at. Taps can be sent at set times (`--tap`).

    ./gradlew :simulator-cli:installDist -Pandroid-simulator.bionic=true
    python3 scripts/apk_triage.py game.apk --seconds 120 \\
      --pref com.example.v2.playerprefs:Gdpr.IsGdprApplicable=0:int --tap 540,1200@40

docs/design/SIMULATOR_TRIAGE.md has the loop this is the first step of.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / ".github" / "scripts"))

import simulator_smoke as smoke  # noqa: E402

DEFAULT_CLI = ROOT / "simulator/cli/build/install/android-simulator/bin/android-simulator"

# Screenshots are sampled on a grid this many pixels apart.
GRID = 8
# Below this share of drawn samples a screen reads as blank; below this share of changed samples
# between two screenshots, as unchanged.
BLANK_BELOW = 0.01
STILL_BELOW = 0.002
# The report shows this many stubbed service methods; report.json has them all.
STUBS_SHOWN = 30


def samples(rows: list[bytes], width: int, height: int) -> list[bytes]:
    return [rows[y][x * 4 : x * 4 + 4] for y in range(0, height, GRID) for x in range(0, width, GRID)]


def screen_metrics(grid: list[bytes], previous: list[bytes] | None) -> dict:
    """The share of [grid] that is not its most common colour, and that differs from [previous]."""
    counts: dict[bytes, int] = {}
    for pixel in grid:
        counts[pixel] = counts.get(pixel, 0) + 1
    background, most = max(counts.items(), key=lambda item: item[1])
    metrics = {
        "drawn": round(1 - most / len(grid), 4),
        "background": "#" + background[:3].hex(),
        "colours": len(counts),
    }
    if previous is not None and len(previous) == len(grid):
        changed = sum(1 for a, b in zip(grid, previous) if a != b)
        metrics["changed"] = round(changed / len(grid), 4)
    return metrics


def parse_pref(text: str) -> dict:
    """`name:key=value[:type]` as the `prefs set` command's fields."""
    name, sep, rest = text.partition(":")
    key, eq, value = rest.partition("=")
    if not sep or not eq or not name or not key:
        raise argparse.ArgumentTypeError(f"--pref is name:key=value[:type], not {text!r}")
    fields = {"op": "set", "name": name, "key": key, "value": value}
    value_part, colon, kind = value.rpartition(":")
    if colon and kind in ("string", "int", "long", "float", "boolean"):
        fields["value"], fields["type"] = value_part, kind
    return fields


def parse_tap(text: str) -> tuple[float, int, int]:
    """`x,y@seconds` as (seconds, x, y)."""
    where, at, when = text.partition("@")
    x, comma, y = where.partition(",")
    try:
        return float(when), int(x), int(y)
    except ValueError:
        raise argparse.ArgumentTypeError(f"--tap is x,y@seconds, not {text!r}") from None


def verdicts(report: dict) -> list[str]:
    """The report's headline, a line each: what a reader should look at first."""
    lines = []
    if report.get("ready_ms") is None:
        lines.append(f"**Did not start:** {report.get('failure') or 'no ready event'}")
    elif report.get("failure"):
        lines.append(f"**Failed during the run:** {report['failure']}")
    if report.get("exited") is not None and report.get("exited_early"):
        lines.append(f"**Exited** during the run (exit {report['exited']}).")
    shots = report.get("screenshots", [])
    if shots:
        last = shots[-1]["metrics"]
        if last["drawn"] < BLANK_BELOW:
            lines.append(f"**Blank screen** at {shots[-1]['seconds']:g} s (all {last['background']}).")
        later = [s["metrics"].get("changed") for s in shots[1:]]
        if later and all(c is not None and c < STILL_BELOW for c in later):
            lines.append("**The screen did not change** between screenshots.")
        elif later and later[-1] is not None and later[-1] < STILL_BELOW:
            lines.append(f"The screen stopped changing before {shots[-1]['seconds']:g} s.")
    counts = (report.get("errors") or {}).get("counts") or {}
    if counts.get("simulator"):
        lines.append(
            f"**{counts['simulator']} simulator error(s):** the simulator refused the app something;"
            " start there."
        )
    if counts.get("network"):
        lines.append(f"{counts['network']} network error(s): hosts the app could not reach.")
    if counts.get("app"):
        lines.append(f"{counts['app']} app error(s) in its own logs.")
    if not lines:
        lines.append("Nothing stood out: it started, drew, kept drawing and reported no errors.")
    return lines


def markdown(report: dict) -> str:
    out = [f"# Triage: {report['apk']}", ""]
    out += [f"- {line}" for line in verdicts(report)]
    out += ["", "## Run", ""]
    out.append(f"- Started in {report['ready_ms']} ms" if report.get("ready_ms") is not None else "- Never ready")
    if report.get("prefs"):
        out.append(
            "- Preferences set, then restarted with its data kept: "
            + ", ".join(f"`{p['name']}:{p['key']}={p['value']}`" for p in report["prefs"])
        )
    for tap in report.get("taps", []):
        out.append(f"- Tapped ({tap['x']}, {tap['y']}) at {tap['seconds']:g} s")
    out.append(f"- Ran {report.get('seconds', 0):g} s; exit {report.get('exited')}")
    if report.get("screenshots"):
        out += ["", "## Screen", "", "| s | drawn | changed | colours | file |", "| --- | --- | --- | --- | --- |"]
        for shot in report["screenshots"]:
            m = shot["metrics"]
            changed = "" if m.get("changed") is None else f"{m['changed']:.1%}"
            out.append(
                f"| {shot['seconds']:g} | {m['drawn']:.1%} | {changed} | {m['colours']} | "
                f"`{shot['file']}` |"
            )
    errors = report.get("errors")
    out += ["", "## Errors", ""]
    if errors is None:
        out.append(f"No report: {report.get('errors_unavailable', 'the run ended first')}.")
    elif not errors.get("errors"):
        out.append("None reported.")
    else:
        out += ["| source | area | message | count |", "| --- | --- | --- | --- |"]
        for e in errors["errors"]:
            message = e["message"].replace("|", "\\|")
            if len(message) > 300:
                message = message[:300] + "…"
            out.append(f"| {e['source']} | {e['area']} | {message} | {e['count']} |")
        if errors.get("dropped"):
            out.append(f"\n{errors['dropped']} more distinct errors were not kept.")
    stubs = report.get("service_stubs")
    if stubs is not None:
        out += ["", "## System services nothing answered", ""]
        if not stubs.get("stubs"):
            out.append(
                f"None: no call reached an empty proxy ({stubs.get('services', 0)} services watched)."
            )
        else:
            out += [
                f"{stubs['calls']} calls to {stubs['methods']} methods got a default (null, zero or"
                " false) from an empty proxy. Not all matter: a `void` is usually a notification.",
                "",
                "| service | interface | method | returns | count |",
                "| --- | --- | --- | --- | --- |",
            ]
            for stub in stubs["stubs"][:STUBS_SHOWN]:
                out.append(
                    f"| {stub['service']} | {stub['interface']} | {stub['method']} |"
                    f" {stub['returns']} | {stub['count']} |"
                )
            if stubs["methods"] > STUBS_SHOWN:
                out.append(f"\n{stubs['methods'] - STUBS_SHOWN} more are in `report.json`.")
    out += ["", f"The whole log is `{report['log']}`.", ""]
    return "\n".join(out)


def run(args: argparse.Namespace) -> dict:
    out = args.out
    out.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ)
    if args.java:
        env["JAVA_HOME"] = args.java
    command = [str(args.cli), str(args.apk), "--headless", "--control", "stdio", "--sdk", str(args.sdk)]
    if args.java:
        command += ["--java", args.java]
    command += getattr(args, "sim_arg", None) or []
    report: dict = {
        "apk": str(args.apk),
        "log": str(out / "log.txt"),
        "prefs": args.pref,
        "taps": [],
        "screenshots": [],
    }
    started = time.monotonic()
    sim = smoke.Simulator(command, out / "log.txt", env)
    try:
        try:
            sim.wait_for(lambda o: o.get("event") == "ready", args.startup_timeout, "ready")
        except smoke.SmokeFailure as e:
            report["failure"] = str(e)
            return report
        report["ready_ms"] = int((time.monotonic() - started) * 1000)
        if args.pref:
            for pref in args.pref:
                sim.command("prefs", **pref)
            sim.command("restart", timeout=args.startup_timeout)
        begin = time.monotonic()
        taps = sorted(args.tap)
        previous = None
        for seconds in sorted(set(args.shots + [args.seconds])):
            if seconds > args.seconds:
                continue
            while taps and taps[0][0] <= seconds and sim.process.poll() is None:
                when, x, y = taps.pop(0)
                time.sleep(max(0.0, when - (time.monotonic() - begin)))
                if sim.process.poll() is not None:
                    break
                sim.command("tap", x=x, y=y)
                report["taps"].append({"seconds": when, "x": x, "y": y})
            time.sleep(max(0.0, seconds - (time.monotonic() - begin)))
            if sim.process.poll() is not None:
                break
            path = out / f"t{seconds:g}s.png"
            sim.command("screenshot", path=str(path))
            width, height, rows = smoke.decode_png(path.read_bytes())
            grid = samples(rows, width, height)
            report["screenshots"].append(
                {"seconds": seconds, "file": path.name, "metrics": screen_metrics(grid, previous)}
            )
            previous = grid
        report["seconds"] = round(time.monotonic() - begin, 1)
        if sim.process.poll() is None:
            try:
                report["errors"] = sim.command("errors")
            except (smoke.SmokeFailure, OSError) as e:
                report["errors_unavailable"] = str(e)
            try:
                report["service_stubs"] = sim.command("serviceStubs")
            except (smoke.SmokeFailure, OSError):
                pass  # a simulator from before the command: no section
        else:
            report["exited_early"] = True
    except (smoke.SmokeFailure, OSError) as e:
        # OSError: a write to a simulator that has just exited (BrokenPipeError). The run so far
        # is still worth a report.
        report["failure"] = f"{type(e).__name__}: {e}" if isinstance(e, OSError) else str(e)
        if sim.process.poll() is not None:
            report["exited_early"] = True
    finally:
        report["exited"] = sim.close()
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--out", type=Path, help="where the report goes (build/triage/<apk>)")
    parser.add_argument("--cli", type=Path, default=DEFAULT_CLI, help="the android-simulator launcher")
    parser.add_argument(
        "--java",
        default=os.environ.get("COMPOSE_PREVIEW_SIMULATOR_JAVA") or os.environ.get("JAVA_HOME"),
        help="a JDK 21+ home for the simulator",
    )
    parser.add_argument("--sdk", type=int, default=36)
    parser.add_argument("--seconds", type=float, default=120, help="how long to watch it after it starts")
    parser.add_argument(
        "--shots",
        type=lambda s: [float(x) for x in s.split(",") if x],
        default=[10, 30, 60],
        help="screenshot times in seconds, comma-separated (the end of the run is always one)",
    )
    parser.add_argument("--pref", type=parse_pref, action="append", default=[], metavar="NAME:KEY=VALUE[:TYPE]")
    parser.add_argument("--tap", type=parse_tap, action="append", default=[], metavar="X,Y@SECONDS")
    parser.add_argument(
        "--sim-arg",
        action="append",
        default=[],
        metavar="ARG",
        help="one more argument for the simulator (repeatable), e.g. --sim-arg=--fake-services --sim-arg=unity",
    )
    parser.add_argument("--startup-timeout", type=float, default=600)
    args = parser.parse_args()
    args.out = args.out or ROOT / "build" / "triage" / args.apk.stem
    report = run(args)
    (args.out / "report.json").write_text(json.dumps(report, indent=1) + "\n")
    text = markdown(report)
    (args.out / "report.md").write_text(text)
    print(text)
    return 0 if report.get("ready_ms") is not None and not report.get("failure") else 1


if __name__ == "__main__":
    sys.exit(main())
