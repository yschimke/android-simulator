"""Idea 2: fuzz a Wear OS (or phone) app's Data Layer with the control channel as its peer.

`--data-layer agent` already lets the control channel play every peer device. This uses that to
fuzz: it connects a peer, listens to what the app sends (the paths it messages, the data items it
puts, the capabilities it looks for), and answers with mutations of the same: messages on the paths
the app uses and on near misses, data items with fields missing, of the wrong type, empty, huge or
nested, requests left unanswered until they time out, the peer leaving mid-request and coming back
with other capabilities. Now and then it taps something on screen too, since many apps only send
once a person does something, and what they send then is what it learns the paths from. It stops at the first app error and prints the frames that led to it.

    python3 examples/datalayer_fuzz.py wear-debug.apk --rounds 300 --seed 3
"""

from __future__ import annotations

import argparse
import base64
import json
import random

from _proto import Simulator, SimulatorError, clickables, label_of

SEED_PATHS = ["/start", "/sync", "/data", "/config", "/ping"]
SEED_CAPABILITIES = ["phone_app", "wear_app", "verify_remote_app"]


def mutate_value(rng: random.Random, value):
    choice = rng.randrange(6)
    if choice == 0:
        return None
    if choice == 1:
        return ""
    if choice == 2:
        return "x" * rng.choice([1, 1000, 100_000])
    if choice == 3:
        return {"type": "long", "value": rng.choice([0, -1, 2**63 - 1])}
    if choice == 4:
        return [value, value]
    return {"nested": value}


def mutate_map(rng: random.Random, data_map: dict) -> dict:
    out = dict(data_map) or {"value": "seed"}
    for _ in range(rng.randint(1, 3)):
        key = rng.choice(list(out) + ["unexpected"])
        if rng.random() < 0.3:
            out.pop(key, None)
        else:
            out[key] = mutate_value(rng, out.get(key))
    return {k: v for k, v in out.items() if v is not None}


def near_miss(rng: random.Random, path: str) -> str:
    return rng.choice([path + "/", path.upper(), path + "/extra", path.rstrip("/") + "?q=1", "/"])


def payload(rng: random.Random, maps: dict[str, dict]) -> dict:
    kind = rng.randrange(3)
    if kind == 0 and maps:
        return {"dataMap": mutate_map(rng, rng.choice(list(maps.values())))}
    if kind == 1:
        return {"data": base64.b64encode(rng.randbytes(rng.choice([0, 1, 64, 4096]))).decode()}
    return {"text": rng.choice(["", "null", "{}", "{\"a\":", "\u0000", "🙂" * 50])}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("apk")
    parser.add_argument("--rounds", type=int, default=200)
    parser.add_argument("--seed", type=int, default=None)
    parser.add_argument("--window", action="store_true")
    opts, extra = parser.parse_known_args()

    seed = opts.seed if opts.seed is not None else random.randrange(1 << 30)
    rng = random.Random(seed)
    print(f"seed {seed}")
    paths: set[str] = set(SEED_PATHS)
    maps: dict[str, dict] = {}
    pending: list[str] = []
    sent: list[dict] = []

    def learn(event: dict) -> None:
        if event.get("kind") != "send":
            return
        if event.get("path"):
            paths.add(event["path"])
        if event.get("type") == "data" and isinstance(event.get("dataMap"), dict):
            maps[event["path"]] = event["dataMap"]
        if event.get("requestId"):
            pending.append(event["requestId"])

    with Simulator([opts.apk], args=["--data-layer", "agent", *extra], window=opts.window) as sim:
        sim.on("datalayer", learn)
        capabilities = rng.sample(SEED_CAPABILITIES, 2)
        sim.cmd("dataLayer", action="connect", capabilities=capabilities)
        sim.wait_still()

        for i in range(opts.rounds):
            mark = sim.mark()
            path = rng.choice(sorted(paths))
            if rng.random() < 0.3:
                path = near_miss(rng, path)
            roll = rng.random()
            if roll < 0.1:
                labels = [label_of(n) for n in clickables(sim)]
                if labels:
                    label = rng.choice(labels)
                    try:
                        sim.tap(label)
                    except SimulatorError:
                        pass
                    sent.append({"tap": label})
                    continue
            if pending and roll < 0.2:
                frame = {"action": "reply", "requestId": pending.pop(0), **payload(rng, maps)}
                if rng.random() < 0.3:
                    frame = {"action": "reply", "requestId": frame["requestId"], "error": "fuzz"}
            elif roll < 0.5:
                frame = {"action": "message", "path": path, **payload(rng, maps)}
            elif roll < 0.8:
                frame = {"action": "put", "path": path, **payload(rng, maps)}
            elif roll < 0.9:
                frame = {"action": "delete", "path": path}
            elif roll < 0.95:
                frame = {"action": "disconnect"}
            else:
                frame = {"action": "connect", "capabilities": rng.sample(SEED_CAPABILITIES, rng.randint(0, 3))}
            sent.append(frame)
            try:
                sim.cmd("dataLayer", **frame)
            except SimulatorError as e:
                sent[-1]["refused"] = str(e)
            sim.wait_still(1000)
            errors = sim.app_errors(mark)
            if errors:
                print(f"app error after {i + 1} frames: {json.dumps(errors[0])[:400]}")
                for frame in sent[-5:]:
                    print("  ", json.dumps(frame)[:200])
                raise SystemExit(1)
        print(f"{opts.rounds} frames over {len(paths)} paths, no app errors")


if __name__ == "__main__":
    main()
