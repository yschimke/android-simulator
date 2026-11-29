"""Makes `android_simulator` importable for the peers here: the installed package, else this
repository's `clients/python`. Also `on_every`, for a peer's handlers."""

import os
import sys
import threading

try:
    import android_simulator  # noqa: F401
except ImportError:
    sys.path.insert(
        0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "clients", "python")
    )


def on_every(sim, match, handler) -> None:
    """`sim.on(match, handler)`, plus the events [match] selects that arrived before it.

    A peer's events can be waiting on its stdin when it starts (the app opened a page, or sent
    its hello, while the process was starting), and `Simulator.peer()` reads and dispatches them
    at once, before any handler is registered; `on` only sees later ones. Each event reaches
    [handler] once, whichever path finds it first.
    """
    seen: set[int] = set()
    lock = threading.Lock()

    def once(event: dict) -> None:
        if not match(event):
            return
        with lock:
            if id(event) in seen:
                return
            seen.add(id(event))
        handler(event)

    sim.on(lambda e: True, once)
    for event in sim.events:
        once(event)
