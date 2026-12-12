#!/usr/bin/env python3
"""Validates what a device's hubs carried against the published wire contracts (docs/schema).

Run the simulator with SIM_WIRE_LOG set to a directory: each hub (DataLayerHub) records every frame
it routes there, one JSON object a line, a file per hub. Then:

    python3 scripts/wire_check.py "$SIM_WIRE_LOG"/*.jsonl

A file is a device bus (sim-device-bus/1, with sim-sysui/1 for the world's own ops) when it carries
a request, reply or broadcast, or a hello that says what it `speaks`; otherwise it is a Data Layer
(wear-datalayer/1). Every frame is validated against its bus's schema, every reply's body against
its op's reply (matched to its request by asker and id), and every request must come from a node
that said hello. Exits 1 and prints each violation, at most --max of them, when any frame breaks
its contract; 2 when jsonschema is missing.
"""

import argparse
import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCHEMAS = os.path.join(ROOT, "docs", "schema")
DEVICE_ONLY = {"request", "reply", "broadcast"}


def load(name):
    with open(os.path.join(SCHEMAS, name), encoding="utf-8") as f:
        return json.load(f)


class Contracts:
    """The schemas, and a validator for each frame and op reply, built once."""

    def __init__(self):
        import jsonschema
        from referencing import Registry, Resource

        self.jsonschema = jsonschema
        names = ("android-values", "sim-transport", "sim-device-bus", "sim-sysui", "wear-datalayer")
        self.schemas = {n: load(n + ".schema.json") for n in names}
        registry = Registry()
        for schema in self.schemas.values():
            registry = registry.with_resource(schema["$id"], Resource.from_contents(schema))
        self.registry = registry
        self.device = self.validator(self.schemas["sim-device-bus"])
        self.sysui_request = self.ref("sim-sysui", "#/$defs/request")
        self.datalayer = self.validator(self.schemas["wear-datalayer"])
        self.device_ops = self.schemas["sim-device-bus"]["$defs"]["ops"]
        self.sysui_ops = self.schemas["sim-sysui"]["$defs"]["ops"]
        self.replies = {}

    def validator(self, schema):
        return self.jsonschema.Draft202012Validator(schema, registry=self.registry)

    def ref(self, name, pointer):
        return self.validator({"$ref": self.schemas[name]["$id"] + pointer})

    def reply(self, op):
        if op not in self.replies:
            if op in self.sysui_ops:
                self.replies[op] = self.ref("sim-sysui", "#/$defs/ops/%s/reply" % op)
            elif op in self.device_ops and self.device_ops[op]["reply"] is not False:
                self.replies[op] = self.ref("sim-device-bus", "#/$defs/ops/%s/reply" % op)
            else:
                self.replies[op] = None
        return self.replies[op]


def is_device_bus(frames):
    return any(f.get("type") in DEVICE_ONLY or (f.get("type") == "hello" and "speaks" in f)
               for f in frames)


def errors(validator, instance):
    """The one error that best says why [instance] fails, if it does: through `oneOf`s and `allOf`s
    to the field that broke, rather than "is not valid under any of the given schemas"."""
    from jsonschema.exceptions import best_match

    error = best_match(validator.iter_errors(instance))
    if error is None:
        return
    while error.context:
        error = best_match(error.context)
    where = "/".join(str(p) for p in error.absolute_path) or "(frame)"
    yield "%s: %s" % (where, error.message[:300])


def check(contracts, frames):
    """Each violation in one hub's [frames], as (line, frame, message)."""
    device = is_device_bus(frames)
    joined = set()
    asked = {}
    for line, frame in enumerate(frames, 1):
        kind = frame.get("type")
        if device:
            if kind == "request" and frame.get("op") in contracts.sysui_ops:
                found = list(errors(contracts.sysui_request, frame))
            else:
                found = list(errors(contracts.device, frame))
            if kind == "hello":
                joined.add(frame.get("from"))
            elif kind == "bye":
                joined.discard(frame.get("from"))
            elif kind == "request":
                if frame.get("from") not in joined:
                    found.append("a request from %s, which never said hello" % frame.get("from"))
                asked[(frame.get("from"), frame.get("id"))] = frame.get("op")
            elif kind == "reply":
                op = asked.pop((frame.get("to"), frame.get("id")), None)
                if op is None:
                    found.append("a reply to no request of %s's numbered %s"
                                 % (frame.get("to"), frame.get("id")))
                elif "body" in frame and contracts.reply(op) is not None:
                    found += ["%s reply body: %s" % (op, e)
                              for e in errors(contracts.reply(op), frame["body"])]
        else:
            found = list(errors(contracts.datalayer, frame))
        for message in found:
            yield line, frame, message


def read(path):
    frames = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            if line.strip():
                frames.append(json.loads(line))
    return frames


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("logs", nargs="+", help="hub recordings (SIM_WIRE_LOG's *.jsonl)")
    parser.add_argument("--max", type=int, default=50, help="violations to print (default 50)")
    args = parser.parse_args(argv)
    try:
        contracts = Contracts()
    except ImportError:
        print("wire_check needs jsonschema (pip install jsonschema)", file=sys.stderr)
        return 2
    total = frames = 0
    for path in args.logs:
        recorded = read(path)
        frames += len(recorded)
        bus = "sim-device-bus/1" if is_device_bus(recorded) else "wear-datalayer/1"
        for line, frame, message in check(contracts, recorded):
            total += 1
            if total <= args.max:
                summary = json.dumps(frame, ensure_ascii=False)
                print("%s:%d (%s): %s\n    %s" % (path, line, bus, message,
                                                  summary if len(summary) < 400 else summary[:400] + "…"))
    print("%d frames in %d recordings, %d violations" % (frames, len(args.logs), total))
    return 1 if total else 0


if __name__ == "__main__":
    sys.exit(main())
