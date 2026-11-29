"""pytest plugin: a failing test's simulator evidence (`android_simulator.testing.save_failure`).

Registered through the package's `pytest11` entry point, so installing the client is enough; or
add `pytest_plugins = ["android_simulator.pytest_plugin"]` to a `conftest.py` when the client is on
`PYTHONPATH` instead. A test that fails in setup or in its body has its evidence saved from each
`Simulator` among its fixtures (and a test class's `self.sim`), named after its node id, before
the fixtures are torn down. The files are recorded as the test's user properties (`screenshot`
for the PNG, `artifact` for the rest), which `--junitxml` writes. Tests without a simulator are not touched.
"""

from __future__ import annotations

import pytest

from .simulator import Simulator
from .testing import save_failure


def _simulators(item) -> list:
    found = []
    for value in (getattr(item, "funcargs", None) or {}).values():
        if isinstance(value, Simulator) and value not in found:
            found.append(value)
    instance = getattr(item, "instance", None)
    sim = getattr(instance, "sim", None) if instance is not None else None
    if isinstance(sim, Simulator) and sim not in found:
        found.append(sim)
    return found


@pytest.hookimpl(hookwrapper=True)
def pytest_runtest_makereport(item, call):
    outcome = yield
    report = outcome.get_result()
    if not report.failed or report.when not in ("setup", "call"):
        return
    try:
        sims = _simulators(item)
        for index, sim in enumerate(sims):
            name = item.nodeid if len(sims) == 1 else f"{item.nodeid}-{index}"
            for path in save_failure(sim, name, report.longreprtext):
                kind = "screenshot" if path.endswith(".png") else "artifact"
                item.user_properties.append((kind, path))
    except Exception as e:  # never replace the test's own failure
        print(f"android_simulator: evidence for {item.nodeid} failed: {e!r}")
