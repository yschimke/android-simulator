#!/usr/bin/env python3
"""The paired watch's side of the Wearable Data Layer, as a simulator peer (with `--data-layer
agent`): logs each frame the phone app sends the watch, one line each on stderr
(`[peer watch] data /path {…}`), so a manual run or a test log shows what the watch would get.

    peer:
      - { name: watch, command: [python3, peers/watch_node.py], events: [datalayer] }

It answers nothing: a request the app sends waits, as for a watch whose app doesn't reply, until
the test answers it (`dataLayer` `reply`) or the request times out.
"""

import json
import threading

import _client  # noqa: F401  (puts android_simulator on the path)
from android_simulator import Simulator


def describe(event: dict) -> str:
    kind = event.get("type") or event.get("kind")
    if kind == "hello":
        return f"hello from {event.get('name')} ({event.get('package')}) {event.get('capabilities')}"
    path = event.get("path") or event.get("uri") or ""
    body = event.get("dataMap") or event.get("text") or ""
    if isinstance(body, (dict, list)):
        body = json.dumps(body, sort_keys=True)
    return f"{kind} {path} {body}"[:2000].strip()


if __name__ == "__main__":
    sim = Simulator.peer()
    seen: set[int] = set()
    lock = threading.Lock()

    def log(event: dict) -> None:
        if event.get("event") != "datalayer" or event.get("kind") != "send":
            return
        with lock:
            if id(event) in seen:
                return
            seen.add(id(event))
        print(describe(event))

    sim.on(lambda e: True, log)
    # Frames read before the handler was registered.
    for event in sim.events:
        log(event)
    sim.serve()
