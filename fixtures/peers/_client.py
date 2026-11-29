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
    [handler] once and in the order it arrived, one at a time: live events that come while the
    earlier ones are replayed wait for the replay (a handler can rebuild frames across writes).
    """
    seen: set[int] = set()
    pending: list[dict] = []
    replaying = True
    state = threading.Lock()  # guards replaying and pending
    serial = threading.Lock()  # one handler call at a time

    def deliver(event: dict) -> None:
        if id(event) in seen:
            return
        seen.add(id(event))
        handler(event)

    def live(event: dict) -> None:
        if not match(event):
            return
        with state:
            if replaying:
                pending.append(event)
                return
        with serial:
            deliver(event)

    sim.on(lambda e: True, live)
    with serial:
        # The client appends an event to `events` before dispatching it, so every event not in
        # this copy arrives (in `pending`, or live) after all of those in it.
        for event in sim.events:
            if match(event):
                deliver(event)
        while True:
            with state:
                if not pending:
                    replaying = False
                    break
                batch = pending[:]
                pending.clear()
            for event in batch:
                deliver(event)
