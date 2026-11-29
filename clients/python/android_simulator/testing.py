"""Evidence from a failing simulator test, and JUnit XML for CI, standard library only.

When a test fails, what the screen showed is the first thing anyone asks. `save_failure(sim, name)`
writes it to the artifacts directory (`$SIM_ARTIFACTS`, else `build/simulator/artifacts`), each
file named after the test:

    <name>.png          the screen (`screenshot`)
    <name>.nodes.json   the UI tree (`hierarchy`)
    <name>.logcat.txt   the app's log (`logcat` `op: dump`)
    <name>.har          the HTTP exchanges, when the network inspector was recording
    <name>.pcapng       the TCP capture, when the session was started with `SIM_CAPTURE_NETWORK=1`
    <name>.stderr.txt   the tail of the simulator's stderr, when the session has a `log=` file
    <name>.events.json  the last events
    <name>.error.txt    the failure itself

Each part is best effort: a simulator that has exited still leaves the stderr tail, the events and
the error, and nothing here ever raises or replaces the test's own failure.

unittest: derive from `SimulatorTestCase` (or mix `CaptureOnFailure` into your own base) and keep
the session in `self.sim`; a test or `setUp` that fails or errors saves its evidence before
`tearDown` closes the session:

    class SettingsTest(SimulatorTestCase):
        def setUp(self):
            self.sim = Simulator([APK], args=["--launcher"], log="build/simulator/sim.log")
            self.sim.wait_ready()

        def tearDown(self):
            self.sim.close()

pytest: the `android_simulator` plugin (registered by the package's `pytest11` entry point) does
the same for any test whose fixtures include a `Simulator`, or whose class instance has a `sim`.

JUnit XML: `python3 -m android_simulator.testing` takes `python3 -m unittest`'s arguments
(`discover -s simulator -p 'test_*.py'`) and also writes `$SIM_JUNIT` (default
`<artifacts>/junit/unittest.xml`), each failure with the screenshot it saved as a property. For
pytest, `--junitxml`.
"""

from __future__ import annotations

import functools
import inspect
import json
import os
import re
import shutil
import sys
import time
import traceback
import unittest
from typing import Any, Iterable
from xml.etree import ElementTree

# unittest leaves this module's frames (the capturing wrapper) out of a failure's traceback.
__unittest = True

#: Where evidence goes when `$SIM_ARTIFACTS` is unset (relative to the working directory).
DEFAULT_ARTIFACTS = os.path.join("build", "simulator", "artifacts")

_COMMAND_TIMEOUT = 20
_TAIL_LINES = 200


def artifacts_dir() -> str:
    """`$SIM_ARTIFACTS`, else `build/simulator/artifacts`, as an absolute path (not created)."""
    return os.path.abspath(os.environ.get("SIM_ARTIFACTS") or DEFAULT_ARTIFACTS)


def artifact_name(test_id: str) -> str:
    """[test_id] as a file name: anything but letters, digits, `.`, `_` and `-` becomes `_`."""
    return re.sub(r"[^A-Za-z0-9._-]+", "_", test_id).strip("_") or "test"


def save_failure(
    sim: Any,
    name: str,
    error: "BaseException | str | None" = None,
    directory: str | None = None,
) -> list[str]:
    """Saves what [sim] shows and logged for the failing test [name] (made a file name with
    `artifact_name`) to [directory] (default `artifacts_dir()`); returns the files written. Never
    raises: each part that cannot be had is left out, with a line on stderr."""
    out = os.path.abspath(directory or artifacts_dir())
    base = os.path.join(out, artifact_name(name))
    written: list[str] = []

    def part(what: str, action) -> None:
        try:
            path = action()
            if path and os.path.exists(path):
                written.append(path)
        except Exception as e:  # evidence is best effort: never mask the test's own failure
            print(f"android_simulator: no {what} for {name}: {e}", file=sys.stderr)

    try:
        os.makedirs(out, exist_ok=True)
    except OSError as e:
        print(f"android_simulator: cannot write evidence to {out}: {e}", file=sys.stderr)
        return written

    if error is not None:
        part("error", lambda: _write(base + ".error.txt", _describe(error)))

    if _alive(sim):
        part("screenshot", lambda: _screenshot(sim, base + ".png"))
        part(
            "UI tree",
            lambda: _write_json(
                base + ".nodes.json", sim.cmd("hierarchy", flat=True, timeout=_COMMAND_TIMEOUT)
            ),
        )
        part("logcat", lambda: _logcat(sim, base + ".logcat.txt"))
        part("HTTP exchanges", lambda: _har(sim, base + ".har"))
        part("capture", lambda: _pcap(sim, base + ".pcapng"))
    part("stderr tail", lambda: _stderr_tail(sim, base + ".stderr.txt"))
    part("events", lambda: _write_json(base + ".events.json", list(sim.events)[-_TAIL_LINES:]))
    if written:
        shown = [os.path.basename(p) for p in written]
        print(f"android_simulator: evidence for {name} in {out}: {', '.join(shown)}", file=sys.stderr)
    return written


def _alive(sim: Any) -> bool:
    try:
        return sim.process.poll() is None
    except Exception:
        return False


def _describe(error: "BaseException | str") -> str:
    if isinstance(error, BaseException):
        return "".join(traceback.format_exception(type(error), error, error.__traceback__))
    return str(error)


def _write(path: str, text: str) -> str:
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)
    return path


def _write_json(path: str, value: Any) -> str:
    return _write(path, json.dumps(value, indent=1, default=str))


def _screenshot(sim: Any, path: str) -> str:
    sim.screenshot(path, timeout=_COMMAND_TIMEOUT)
    return path


def _logcat(sim: Any, path: str) -> str | None:
    result = sim.cmd("logcat", op="dump", timeout=_COMMAND_TIMEOUT)
    lines = result.get("lines") if isinstance(result, dict) else None
    if not lines:
        return None
    return _write(path, "\n".join(lines) + "\n")


def _har(sim: Any, path: str) -> str | None:
    status = sim.cmd("http", timeout=_COMMAND_TIMEOUT)
    if not (status.get("recording") or status.get("exchanges")):
        return None
    sim.save_har(path)
    return path


def _pcap(sim: Any, path: str) -> str | None:
    live = getattr(sim, "pcap_path", None)
    if not live:
        return None
    sim.stop_pcap()
    shutil.move(live, path)
    sim.pcap_path = None
    return path


def _stderr_tail(sim: Any, path: str) -> str | None:
    log = getattr(sim, "log_path", None)
    if not log or not os.path.exists(log):
        return None
    with open(log, encoding="utf-8", errors="replace") as f:
        tail = f.readlines()[-_TAIL_LINES:]
    return _write(path, "".join(tail))


# -- unittest ------------------------------------------------------------------------------------


class CaptureOnFailure:
    """A `unittest.TestCase` mixin: when `setUp` or the test fails or errors, `save_failure` runs
    on `simulator()` (default `self.sim`) before `tearDown`, and the files land in
    `self.simulator_artifacts`. Skips and expected failures are left alone, and the failure is
    re-raised unchanged. A failing `subTest` is reported by unittest without reaching here."""

    simulator_artifacts: list

    def simulator(self) -> Any:
        """The session to take evidence from; `self.sim` unless overridden. None: nothing to save."""
        return getattr(self, "sim", None)

    def run(self, result=None):  # type: ignore[override]
        self.simulator_artifacts = []
        name = self._testMethodName  # type: ignore[attr-defined]
        wrapped = {name: getattr(self, name), "setUp": getattr(self, "setUp")}
        # IsolatedAsyncioTestCase: its async set-up too.
        if hasattr(self, "asyncSetUp"):
            wrapped["asyncSetUp"] = getattr(self, "asyncSetUp")
        for attr, original in wrapped.items():
            setattr(self, attr, self._capturing(original))
        try:
            return super().run(result)  # type: ignore[misc]
        finally:
            for attr in wrapped:
                try:
                    delattr(self, attr)
                except AttributeError:
                    pass

    def _capturing(self, method):
        if getattr(method, "__unittest_expecting_failure__", False):
            return method

        def save(error: BaseException) -> None:
            sim = None
            try:
                sim = self.simulator()
            except Exception:
                pass
            if sim is not None:
                self.simulator_artifacts.extend(save_failure(sim, self.id(), error))  # type: ignore[attr-defined]

        # A coroutine method (IsolatedAsyncioTestCase) keeps being one, so unittest awaits it.
        if inspect.iscoroutinefunction(method):

            @functools.wraps(method)
            async def capture_async(*args, **kwargs):
                try:
                    return await method(*args, **kwargs)
                except unittest.SkipTest:
                    raise
                except Exception as error:
                    save(error)
                    raise

            return capture_async

        @functools.wraps(method)
        def capture(*args, **kwargs):
            try:
                return method(*args, **kwargs)
            except unittest.SkipTest:
                raise
            except Exception as error:
                save(error)
                raise

        return capture


class SimulatorTestCase(CaptureOnFailure, unittest.TestCase):
    """`unittest.TestCase` with `CaptureOnFailure`: keep the session in `self.sim`."""


# -- JUnit XML -----------------------------------------------------------------------------------


class JUnitResult(unittest.TextTestResult):
    """A `TextTestResult` that also keeps each test's outcome and duration for `write_junit`."""

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.cases: list[dict] = []
        self._started: dict[str, float] = {}

    def startTest(self, test):
        self._started[test.id()] = time.monotonic()
        super().startTest(test)

    def _case(self, test, outcome: str, detail: str = "") -> None:
        started = self._started.pop(test.id(), None)
        test_id = test.id()
        classname, _, method = test_id.rpartition(".")
        self.cases.append(
            {
                "classname": classname or test_id,
                "name": method or test_id,
                "time": time.monotonic() - started if started else 0.0,
                "outcome": outcome,
                "detail": detail,
                "artifacts": list(getattr(test, "simulator_artifacts", None) or []),
            }
        )

    def addSuccess(self, test):
        super().addSuccess(test)
        self._case(test, "passed")

    def addFailure(self, test, err):
        super().addFailure(test, err)
        self._case(test, "failure", self._exc_info_to_string(err, test))

    def addError(self, test, err):
        super().addError(test, err)
        self._case(test, "error", self._exc_info_to_string(err, test))

    def addSkip(self, test, reason):
        super().addSkip(test, reason)
        self._case(test, "skipped", reason)

    def addExpectedFailure(self, test, err):
        super().addExpectedFailure(test, err)
        self._case(test, "passed")

    def addUnexpectedSuccess(self, test):
        super().addUnexpectedSuccess(test)
        self._case(test, "failure", "unexpected success")

    def addSubTest(self, test, subtest, err):
        super().addSubTest(test, subtest, err)
        if err is not None:
            failed = issubclass(err[0], test.failureException)
            self._case(subtest, "failure" if failed else "error", self._exc_info_to_string(err, test))


def write_junit(cases: Iterable[dict], path: str, suite: str = "android-simulator") -> str:
    """Writes [cases] (`classname`, `name`, `time`, `outcome`: passed / failure / error / skipped,
    `detail`, `artifacts`) as a JUnit XML report at [path]; each case's artifacts are `property`
    elements (`screenshot`, `artifact`)."""
    cases = list(cases)
    count = lambda outcome: sum(1 for c in cases if c["outcome"] == outcome)  # noqa: E731
    root = ElementTree.Element(
        "testsuite",
        name=suite,
        tests=str(len(cases)),
        failures=str(count("failure")),
        errors=str(count("error")),
        skipped=str(count("skipped")),
        time=f"{sum(c['time'] for c in cases):.3f}",
    )
    for c in cases:
        case = ElementTree.SubElement(
            root, "testcase", classname=c["classname"], name=c["name"], time=f"{c['time']:.3f}"
        )
        if c.get("artifacts"):
            props = ElementTree.SubElement(case, "properties")
            for artifact in c["artifacts"]:
                kind = "screenshot" if artifact.endswith(".png") else "artifact"
                ElementTree.SubElement(props, "property", name=kind, value=artifact)
        if c["outcome"] in ("failure", "error"):
            detail = c.get("detail") or ""
            message = detail.strip().splitlines()[-1] if detail.strip() else c["outcome"]
            element = ElementTree.SubElement(case, c["outcome"], message=message[:500])
            element.text = detail
        elif c["outcome"] == "skipped":
            ElementTree.SubElement(case, "skipped", message=c.get("detail") or "")
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    ElementTree.ElementTree(root).write(path, encoding="utf-8", xml_declaration=True)
    return path


def junit_path() -> str:
    """`$SIM_JUNIT`, else `<artifacts>/junit/unittest.xml`."""
    return os.path.abspath(
        os.environ.get("SIM_JUNIT") or os.path.join(artifacts_dir(), "junit", "unittest.xml")
    )


class JUnitTestRunner(unittest.TextTestRunner):
    """`TextTestRunner` that also writes the run as JUnit XML to [junit] (default `junit_path()`)."""

    resultclass = JUnitResult

    def __init__(self, *args, junit: str | None = None, **kwargs):
        super().__init__(*args, **kwargs)
        self.junit = junit

    def run(self, test):
        result = super().run(test)
        path = write_junit(result.cases, self.junit or junit_path())
        self.stream.writeln(f"JUnit XML: {path}")
        return result


def main(argv: list[str] | None = None) -> None:
    """`python3 -m unittest`, with `JUnitTestRunner`: the same arguments, and the JUnit XML."""
    argv = list(sys.argv if argv is None else argv)
    argv[0] = "python3 -m android_simulator.testing"
    unittest.main(module=None, argv=argv, testRunner=JUnitTestRunner)


if __name__ == "__main__":
    main()
