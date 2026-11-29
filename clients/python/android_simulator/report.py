"""The job summary of a simulator test run, from its JUnit XML and failure evidence.

    python3 report.py --scan build/simulator --artifacts "$SIM_ARTIFACTS" \\
        --artifact-url "$URL" --job-status failure

Reads every JUnit XML file under the `--scan` directories (unittest's through
`android_simulator.testing`, pytest's `--junitxml`, `android-simulator check`'s
`check-results.xml`, Gradle's), and writes to `$GITHUB_STEP_SUMMARY` (else stdout) a table of each
test with its result, duration and screenshot, then, when something failed, the screenshots and the
simulator's stderr tail from `--artifacts` and a link to the uploaded artifact. Each failure whose
traceback names a file in the working tree becomes an `::error file=…,line=…::` annotation, and
`failed-count=<n>` goes to `$GITHUB_OUTPUT`.

Standard library only, and runnable as a file (the reusable workflow runs it from its own checkout,
without installing the client). Exits 0 whatever it finds: the tests' own step carries the result.
"""

from __future__ import annotations

import argparse
import os
import re
import sys
from xml.etree import ElementTree

MAX_ROWS = 150
TAIL_LINES = 30
MAX_TAILS = 3


def _name(test_id: str) -> str:
    # The same as android_simulator.testing.artifact_name, without importing the package.
    return re.sub(r"[^A-Za-z0-9._-]+", "_", test_id).strip("_") or "test"


def junit_files(roots: list[str]) -> list[str]:
    """The `.xml` files at or under [roots], each once."""
    found = []
    for root in roots:
        if os.path.isfile(root):
            found.append(root)
        elif os.path.isdir(root):
            for directory, _, files in os.walk(root):
                found += [os.path.join(directory, f) for f in files]
    return sorted({os.path.realpath(p) for p in found if p.endswith(".xml")})


def read_cases(path: str) -> list[dict]:
    try:
        root = ElementTree.parse(path).getroot()
    except (ElementTree.ParseError, OSError):
        return []
    if root.tag not in ("testsuite", "testsuites"):
        return []
    cases = []
    for case in root.iter("testcase"):
        outcome, detail, message = "passed", "", ""
        for tag in ("failure", "error", "skipped"):
            element = case.find(tag)
            if element is not None:
                outcome = tag
                message = element.get("message") or ""
                detail = element.text or message
                break
        props = {}
        for prop in case.iter("property"):
            props.setdefault(prop.get("name"), []).append(prop.get("value") or "")
        try:
            duration = float(case.get("time") or 0)
        except ValueError:
            duration = 0.0
        cases.append(
            {
                "classname": case.get("classname") or "",
                "name": case.get("name") or "",
                "time": duration,
                "outcome": outcome,
                "message": message,
                "detail": detail,
                "screenshots": props.get("screenshot", []),
                "report": path,
            }
        )
    return cases


def find_screenshot(case: dict, pngs: list[str]) -> str | None:
    if case["screenshots"]:
        return os.path.basename(case["screenshots"][0])
    wanted = _name(f"{case['classname']}.{case['name']}") + ".png"
    for png in pngs:
        if os.path.basename(png) == wanted:
            return os.path.basename(png)
    leaf = _name(case["name"]) + ".png"
    cls = case["classname"].rsplit(".", 1)[-1]
    for png in pngs:
        base = os.path.basename(png)
        if base.endswith(leaf) and cls and cls in base:
            return base
    return None


_PY_FRAME = re.compile(r'File "([^"]+)", line (\d+)')
_PYTEST_FRAME = re.compile(r"^(\S+?\.(?:py|kt|java)):(\d+):", re.M)


def location(detail: str, root: str) -> tuple[str, int] | None:
    """The innermost frame of [detail] in a file under [root] that is not a library's."""
    candidates = [(m.group(1), int(m.group(2))) for m in _PY_FRAME.finditer(detail)]
    candidates += [(m.group(1), int(m.group(2))) for m in _PYTEST_FRAME.finditer(detail)]
    for path, line in reversed(candidates):
        full = os.path.abspath(os.path.join(root, path))
        if "site-packages" in full or os.sep + "android_simulator" + os.sep in full:
            continue
        if full.startswith(os.path.abspath(root) + os.sep) and os.path.exists(full):
            return os.path.relpath(full, root), line
    return None


def _escape(value: str, prop: bool = False) -> str:
    value = value.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    if prop:
        value = value.replace(":", "%3A").replace(",", "%2C")
    return value


def _cell(text: str) -> str:
    return text.replace("|", "\\|").replace("\n", " ")


def _tail(path: str) -> str:
    with open(path, encoding="utf-8", errors="replace") as f:
        return "".join(f.readlines()[-TAIL_LINES:])


def render(
    cases: list[dict],
    artifacts: str,
    artifact_url: str | None,
    job_failed: bool,
    root: str,
) -> tuple[str, list[str], int]:
    """The summary's markdown, the annotation lines and the failed count."""
    pngs = []
    if artifacts and os.path.isdir(artifacts):
        for directory, _, files in os.walk(artifacts):
            pngs += [os.path.join(directory, f) for f in files if f.endswith(".png")]
    failed = [c for c in cases if c["outcome"] in ("failure", "error")]
    lines = ["## Simulator tests", ""]
    counts = {k: sum(1 for c in cases if c["outcome"] == k) for k in ("passed", "skipped")}
    if cases:
        lines.append(
            f"{len(cases)} tests: {counts['passed']} passed, {len(failed)} failed, "
            f"{counts['skipped']} skipped."
        )
    else:
        lines.append("No JUnit XML report was found.")
    if job_failed and not failed:
        lines.append("")
        lines.append("The job failed outside the reported tests: see its log.")
    lines.append("")
    referenced = set()
    if cases:
        icon = {"passed": "✅", "failure": "❌", "error": "❌", "skipped": "⏭️"}
        lines += ["| Test | Result | Time | Screenshot |", "| --- | --- | --- | --- |"]
        ordered = failed + [c for c in cases if c not in failed]
        for c in ordered[:MAX_ROWS]:
            shot = find_screenshot(c, pngs) if c in failed else None
            if shot:
                referenced.add(shot)
            title = f"{c['classname']}.{c['name']}" if c["classname"] else c["name"]
            lines.append(
                f"| `{_cell(title)}` | {icon[c['outcome']]} {c['outcome']} | {c['time']:.1f}s | "
                f"{('`' + shot + '`') if shot else ''} |"
            )
        if len(ordered) > MAX_ROWS:
            lines.append(f"| … {len(ordered) - MAX_ROWS} more passing tests | | | |")
        lines.append("")
    others = sorted(os.path.basename(p) for p in pngs if os.path.basename(p) not in referenced)
    if (failed or job_failed) and others:
        lines.append("Other screenshots in the artifacts: " + ", ".join(f"`{p}`" for p in others[:40]))
        lines.append("")
    if failed:
        tails = []
        if artifacts and os.path.isdir(artifacts):
            tails = sorted(
                os.path.join(artifacts, f) for f in os.listdir(artifacts) if f.endswith(".stderr.txt")
            )
        for path in tails[:MAX_TAILS]:
            lines += [
                f"<details><summary>stderr tail: {os.path.basename(path)}</summary>",
                "",
                "```",
                _tail(path).rstrip(),
                "```",
                "</details>",
                "",
            ]
    if artifact_url and (failed or job_failed):
        lines.append(f"Screenshots, UI trees and logs: [the run's artifacts]({artifact_url}).")
        lines.append("")
    annotations = []
    for c in failed:
        where = location(c["detail"], root)
        title = f"{c['classname']}.{c['name']}" if c["classname"] else c["name"]
        message = c["message"] or (c["detail"].strip().splitlines() or [c["outcome"]])[-1]
        props = f"title={_escape(title, True)}"
        if where:
            props = f"file={_escape(where[0], True)},line={where[1]},{props}"
        annotations.append(f"::error {props}::{_escape(message[:1000])}")
    return "\n".join(lines) + "\n", annotations, len(failed)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--scan", action="append", default=[], help="a directory or file of JUnit XML")
    parser.add_argument("--artifacts", default=os.environ.get("SIM_ARTIFACTS"))
    parser.add_argument("--artifact-url")
    parser.add_argument("--job-status", default="success")
    parser.add_argument("--root", default=os.getcwd(), help="the working tree annotations name")
    args = parser.parse_args(argv)
    roots = [p for s in args.scan for p in s.splitlines() if p.strip()]
    if args.artifacts:
        roots.append(args.artifacts)
    cases = [c for path in junit_files(roots) for c in read_cases(path)]
    markdown, annotations, failed = render(
        cases, args.artifacts or "", args.artifact_url, args.job_status != "success", args.root
    )
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as f:
            f.write(markdown)
    else:
        sys.stdout.write(markdown)
    for line in annotations:
        print(line)
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with open(output, "a", encoding="utf-8") as f:
            f.write(f"failed-count={failed}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
