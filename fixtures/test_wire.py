"""Checks the wire contracts between simulator hosts (docs/design/SIMULATOR_WIRE_CONTRACTS.md):
each schema is a JSON Schema, its sample transcript validates against it, frames it must refuse are
refused, and the frame types it lists are exactly the ones the simulator's code sends and reads.

    python3 -m unittest discover -s fixtures -p 'test_*.py'

The schema checks need jsonschema, and are skipped without it; the check against the code is not.
"""

import glob
import json
import os
import re
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
SCHEMAS = os.path.join(ROOT, "docs", "schema")
SIM = os.path.join(ROOT, "simulator")

try:
    import jsonschema
except ImportError:  # pragma: no cover
    jsonschema = None


def load(name):
    with open(os.path.join(SCHEMAS, name), encoding="utf-8") as f:
        return json.load(f)


def schema_validator(schema):
    """A validator for [schema] that resolves its references to the other schemas here."""
    from referencing import Registry, Resource

    registry = Registry()
    for name in ("android-values.schema.json", "sim-transport.schema.json",
                 "sim-device-bus.schema.json"):
        other = load(name)
        registry = registry.with_resource(other["$id"], Resource.from_contents(other))
    return jsonschema.Draft202012Validator(schema, registry=registry)


def transcript(name):
    with open(os.path.join(HERE, "wire", name), encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def source(*parts):
    with open(os.path.join(SIM, *parts), encoding="utf-8") as f:
        return f.read()


WEARABLE = ("wearable", "src", "main", "java", "ee", "schimke", "composeai", "simulator")


class WearDataLayerTest(unittest.TestCase):
    def setUp(self):
        self.schema = load("wear-datalayer.schema.json")
        self.frames = self.schema["$defs"]["frames"]

    def types(self):
        return {f["properties"]["type"]["const"]: name for name, f in self.frames.items()}

    def test_each_frame_is_named_for_its_type_and_listed(self):
        self.assertEqual(set(self.types().items()), {(n, n) for n in self.frames})
        listed = {entry["$ref"].rsplit("/", 1)[1] for entry in self.schema["oneOf"]}
        self.assertEqual(listed, set(self.frames))
        for name, frame in self.frames.items():
            self.assertIn(frame.get("x-scope"), ("node", "app", "world"), name)
            self.assertIn("description", frame, name)

    def test_the_scopes_are_the_ones_the_code_delivers_to_every_app(self):
        # DataLayerFrames.forApp: these types reach every app of the node, the rest only the
        # app of the sender's package.
        code = source("core", "src", "main", "java", "ee", "schimke", "composeai", "simulator",
                      "DataLayerFrames.java")
        body = code[code.index("static boolean forApp"):]
        body = body[: body.index("default:")]
        node_wide = set(re.findall(r'case "(\w+)":', body))
        # A world's frames reach no app, whatever their type.
        self.assertIn('WORLD_PACKAGE = "android"', code)
        self.assertIn("if (framePackage.equals(WORLD_PACKAGE)) return false;", body)
        declared = {n for n, f in self.frames.items() if f["x-scope"] == "node"}
        self.assertEqual(node_wide, declared)

    def test_it_lists_every_type_the_code_reads(self):
        receive = source(*WEARABLE, "DataLayer.java")
        body = receive[receive.index("switch (frame.optString(\"type\"))"):]
        body = body[: body.index("default:")]
        read = set(re.findall(r'case "(\w+)":', body))
        # Channel frames go to ChannelPipes before the switch.
        pipes = source(*WEARABLE, "ChannelPipes.java")
        read |= set(re.findall(r'case "(channel\w+)":', pipes))
        apps = {n for n, f in self.frames.items() if f["x-scope"] != "world"}
        self.assertEqual(read, apps, "the schema and DataLayer.receive disagree")

    def test_it_lists_every_type_the_code_sends(self):
        sent = set()
        for name in ("DataLayer.java", "ChannelPipes.java", "DataLayerAgent.java"):
            sent |= set(re.findall(r'frame\(\s*"(\w+)"', source(*WEARABLE, name)))
        beacon = source("core", "src", "main", "java", "ee", "schimke", "composeai", "simulator",
                        "NetworkBeacon.java")
        sent |= set(re.findall(r'frame\("(\w+)"\)', beacon))
        hub = source("launch", "src", "main", "kotlin", "ee", "schimke", "composeai", "simulator",
                     "launch", "DataLayerHub.kt")
        sent |= set(re.findall(r'"type":"(\w+)"', hub.replace('\\"', '"')))
        # The worlds' bridging: its frame types are the companion's constants.
        bridge = source("world", "src", "main", "kotlin", "ee", "schimke", "composeai", "simulator",
                        "world", "NotificationBridge.kt")
        constants = dict(re.findall(r'const val (\w+): String = "(\w+)"', bridge))
        sent |= {constants[name] for name in re.findall(r'frame\((\w+),', bridge)}
        self.assertLessEqual(sent, set(self.types()), "a frame the code sends is not in the schema")
        self.assertEqual(sent, set(self.types()), "a frame in the schema is never sent")

    def test_the_transcript_covers_every_frame(self):
        seen = {entry["frame"]["type"] for entry in transcript("wear-datalayer.jsonl")}
        self.assertEqual(seen, set(self.types()))

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_is_a_json_schema_and_the_transcript_validates(self):
        jsonschema.Draft202012Validator.check_schema(self.schema)
        validator = schema_validator(self.schema)
        for entry in transcript("wear-datalayer.jsonl"):
            with self.subTest(entry["note"]):
                validator.validate(entry["frame"])

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_refuses_malformed_frames(self):
        validator = schema_validator(self.schema)
        bad = {
            "no type": {"from": "phone-sim"},
            "an unknown type": {"type": "teleport", "from": "phone-sim"},
            "no sender": {"type": "network", "internet": True},
            "a message to nobody": {"type": "message", "from": "w", "path": "/p"},
            "a response with data and an error": {
                "type": "response", "from": "p", "to": "w", "requestId": 1, "data": "",
                "error": {"code": -5, "message": "x"},
            },
            "a data item outside wear://": {"type": "data", "from": "p", "uri": "/settings"},
            "an asset digest that is not SHA-1": {
                "type": "data", "from": "p", "uri": "wear://p/x", "assets": {"icon": "abc"},
            },
            "a channel chunk over 64 KiB": {
                "type": "channelData", "from": "p", "to": "w", "token": "p/1",
                "data": "A" * 87388,
            },
            "a hello without its app": {"type": "hello", "from": "p"},
            "a remote intent whose extra lost its type": {
                "type": "activity", "from": "w", "to": "p", "package": "a", "requestId": 1,
                "intent": {"action": "a", "extras": {"count": "3"}}},
            # DataLayer.onMessage answers only a requestId other than 0.
            "a request numbered 0": {
                "type": "message", "from": "w", "to": "p", "path": "/p", "requestId": 0,
            },
            # The worlds' frames: always package android, an act always to its node.
            "a world's list from an app": {
                "type": "notifications", "from": "p", "package": "com.a", "notifications": [],
            },
            "a world's act for every node": {
                "type": "notificationAct", "from": "w", "package": "android", "requestId": 1,
                "body": {"package": "com.a", "key": "1", "act": "tap"},
            },
            "a world's act still naming its node": {
                "type": "notificationAct", "from": "w", "to": "p", "package": "android",
                "requestId": 1, "body": {"package": "com.a", "key": "1", "act": "tap", "node": "p"},
            },
            "a world's act answer without its request": {
                "type": "notificationActResult", "from": "p", "to": "w", "package": "android",
                "body": {},
            },
            "a world's act answer that is both an answer and an error": {
                "type": "notificationActResult", "from": "p", "to": "w", "package": "android",
                "requestId": 1, "body": {}, "error": {"code": -5, "message": "x"},
            },
            "a response whose error is a string": {
                "type": "response", "from": "p", "to": "w", "requestId": 1, "error": "x",
            },
            "a response error of no code": {
                "type": "response", "from": "p", "to": "w", "requestId": 1,
                "error": {"message": "x"},
            },
        }
        for why, frame in bad.items():
            with self.subTest(why):
                self.assertFalse(validator.is_valid(frame), why)


HUB = ("launch", "src", "main", "kotlin", "ee", "schimke", "composeai", "simulator", "launch",
       "DataLayerHub.kt")


class SimTransportTest(unittest.TestCase):
    """sim-transport/1: the hub's framing, limits and routing."""

    def setUp(self):
        self.schema = load("sim-transport.schema.json")
        self.entries = transcript("sim-transport.jsonl")

    def test_the_limits_are_the_codes(self):
        hub = source(*HUB)
        limits = self.schema["x-limits"]

        def const(name):
            expr = re.search(r"const val %s: \w+ = ([^\n]+)" % name, hub).group(1)
            return eval(expr.replace("L", "").replace("shl", "<<"))

        self.assertEqual(limits["maxFrameBytes"], const("MAX_FRAME"))
        self.assertEqual(limits["helloDeadlineMs"], const("HELLO_DEADLINE_MILLIS"))
        self.assertEqual(limits["maxConnections"], const("DEFAULT_MAX_CONNECTIONS"))
        self.assertEqual(limits["maxHeldBytes"], const("MAX_HELD_BYTES"))
        link = source(*CORE, "DataLayerLink.java")
        frame = re.search(r"static final int MAX_FRAME = ([^;]+);", link).group(1)
        self.assertEqual(limits["maxFrameBytes"], eval(frame))

    def test_the_transcript_is_routed_as_the_schema_says(self):
        # A model of the hub, as the schema describes it; DataLayerHubTest replays the same
        # transcript against the hub itself.
        hubs = {}
        for e in self.entries:
            with self.subTest(e["note"]):
                hub = hubs.setdefault(e.get("hub", "bus"), {"conns": [], "node": {}, "pkg": {}, "held": {}})
                conns, node, held = hub["conns"], hub["node"], hub["held"]
                if "open" in e:
                    conns.append(e["open"])
                    continue
                frame = e["frame"]
                if "close" in e:
                    gone = e["close"]
                    conns.remove(gone)
                    bye = {"type": "bye", "from": node[gone]}
                    if hub["pkg"].get(gone):
                        bye["package"] = hub["pkg"][gone]
                    self.assertEqual(frame, bye)
                    expected = list(conns)
                elif "released" in e:
                    to = e["released"]
                    self.assertEqual(frame, held[node[to]].pop(0))
                    expected = [to]
                else:
                    sender = e["from"]
                    if frame["type"] == "hello" and sender not in node:
                        node[sender] = frame["from"]
                        hub["pkg"][sender] = frame.get("package")
                    to = frame.get("to")
                    joined = {node[c] for c in conns if c in node}
                    if to is not None and to not in joined and frame["type"] == "reply":
                        expected = []  # it left: dropped, never held
                    elif to is not None and to not in node.values():
                        held.setdefault(to, []).append(frame)
                        expected = []
                    elif to is not None:
                        expected = [c for c in conns if node.get(c) == to]
                    else:
                        expected = [c for c in conns if c != sender]
                self.assertEqual(sorted(e["delivered"]), sorted(expected))
        for hub in hubs.values():
            self.assertEqual({k: v for k, v in hub["held"].items() if v}, {}, "held at the end")

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_is_a_json_schema_and_the_transcript_validates(self):
        jsonschema.Draft202012Validator.check_schema(self.schema)
        validator = jsonschema.Draft202012Validator(self.schema)
        for entry in self.entries:
            if "frame" in entry:
                with self.subTest(entry["note"]):
                    validator.validate(entry["frame"])

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_refuses_malformed_frames(self):
        validator = jsonschema.Draft202012Validator(self.schema)
        for why, frame in {
            "no type": {"from": "a"},
            "no sender": {"type": "request", "to": "a"},
            "a hello from nobody": {"type": "hello", "from": ""},
            "a bye with a body": {"type": "bye", "from": "a", "body": {}},
            "a to that is not a node": {"type": "message", "from": "a", "to": 3},
        }.items():
            with self.subTest(why):
                self.assertFalse(validator.is_valid(frame), why)

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_every_buss_frames_ride_it(self):
        validator = jsonschema.Draft202012Validator(self.schema)
        for name in ("wear-datalayer.jsonl", "sim-sysui.jsonl"):
            for entry in transcript(name):
                with self.subTest(name + ": " + entry["note"]):
                    validator.validate(entry["frame"])


CORE = ("core", "src", "main", "java", "ee", "schimke", "composeai", "simulator")


DEVICE_BUS = "https://github.com/yschimke/android-simulator/docs/schema/sim-device-bus.schema.json"
HANDLER = re.compile(r'DeviceBus\.(on|onBinderThread|onBroadcast)\(\s*([\w."]+)')
CONSTANT = re.compile(r'static final String (\w+)\s*=\s*"([^"]*)"')


def handled():
    """Each op and event an app's simulator handles: (requests, broadcasts), from the code."""
    files = glob.glob(os.path.join(SIM, "*", "src", "main", "java", "**", "*.java"), recursive=True)
    constants = {}
    for f in files:
        with open(f, encoding="utf-8") as text:
            for name, value in CONSTANT.findall(text.read()):
                constants[(os.path.basename(f)[:-5], name)] = value
    ops, events = set(), set()
    for f in files:
        with open(f, encoding="utf-8") as text:
            code = text.read()
        owner = os.path.basename(f)[:-5]
        for kind, arg in HANDLER.findall(code):
            if arg.startswith('"'):
                name = arg.strip('"')
            else:
                key = tuple(arg.split(".")) if "." in arg else (owner, arg)
                name = constants[key]
            (events if kind == "onBroadcast" else ops).add(name)
    return ops, events


class SimDeviceBusTest(unittest.TestCase):
    """sim-device-bus/1: the device bus between a device's processes and its world."""

    def setUp(self):
        self.schema = load("sim-device-bus.schema.json")
        self.ops = self.schema["$defs"]["ops"]
        self.events = self.schema["$defs"]["events"]
        self.entries = transcript("sim-device-bus.jsonl")
        self.sysui = load("sim-sysui.schema.json")

    def test_the_catalogue_is_what_the_code_handles(self):
        ops, events = handled()
        sysui_ops = set(self.sysui["$defs"]["ops"])
        sysui_events = set(self.sysui["$defs"]["broadcast"]["properties"]["event"]["enum"])
        # ping every node answers (DeviceBus registers it as it joins), worldServices the world.
        self.assertEqual(ops - sysui_ops, set(self.ops) - {"ping", "worldServices"})
        self.assertEqual(events - sysui_events, set(self.events))
        self.assertFalse(set(self.ops) & sysui_ops)
        world = source("world", "src", "main", "kotlin", "ee", "schimke", "composeai", "simulator",
                       "world", "World.kt")
        for op in ("ping", "worldServices", "binderTransact"):
            self.assertIn('"%s"' % op, world, op)

    def test_each_op_and_event_binds_its_body(self):
        rules = self.schema["$defs"]["frames"]["request"]["allOf"]
        self.assertEqual({r["if"]["properties"]["op"]["const"] for r in rules}, set(self.ops))
        rules = self.schema["$defs"]["frames"]["broadcast"]["allOf"]
        self.assertEqual({r["if"]["properties"]["event"]["const"] for r in rules}, set(self.events))
        for name, op in self.ops.items():
            for key in ("description", "x-from", "x-to", "request", "reply"):
                self.assertIn(key, op, name)
            self.assertIn(op["x-thread"], ("main", "binder"), name)

    def test_the_transcript_asks_and_answers_every_op(self):
        asked = {e["op"] for e in self.entries if e["frame"]["type"] == "request"}
        heard = {e["op"] for e in self.entries if e["frame"]["type"] == "broadcast"}
        # An op outside the catalogue is there only to be refused: UNKNOWN_TRANSACTION.
        unknown = {e["frame"]["error"]["code"] for e in self.entries
                   if e["op"] not in self.ops and e["frame"]["type"] == "reply"}
        self.assertEqual(unknown, {-74})
        self.assertEqual(asked & set(self.ops), set(self.ops))
        self.assertEqual(heard, set(self.events))
        open_ids = {}
        joined = set()
        for e in self.entries:
            frame = e["frame"]
            if frame["type"] == "hello":
                joined.add(frame["from"])
            elif frame["type"] == "bye":
                # What waited on the node that left fails with DEAD_OBJECT: processExit's, here.
                for key, (asker, asked_of, op) in list(open_ids.items()):
                    if asked_of == frame["from"]:
                        self.assertIs(self.ops[op]["reply"], False, op)
                        del open_ids[key]
            elif frame["type"] == "request":
                self.assertIn(frame["from"], joined, e["note"])
                open_ids[(frame["from"], frame["id"])] = (frame["from"], frame["to"], frame["op"])
            elif frame["type"] == "reply":
                asker, asked_of, op = open_ids.pop((frame["to"], frame["id"]))
                self.assertEqual((frame["from"], op), (asked_of, e["op"]), e["note"])
        self.assertEqual(open_ids, {})

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_is_a_json_schema_and_the_transcript_validates(self):
        jsonschema.Draft202012Validator.check_schema(self.schema)
        validator = schema_validator(self.schema)
        for entry in self.entries:
            with self.subTest(entry["note"]):
                validator.validate(entry["frame"])
                if entry["frame"]["type"] == "reply" and "body" in entry["frame"]:
                    self.reply_validator(entry["op"]).validate(entry["frame"]["body"])

    def reply_validator(self, op):
        return schema_validator(
            {"$id": self.schema["$id"], "$ref": "#/$defs/ops/%s/reply" % op, "$defs": self.schema["$defs"]})

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_refuses_malformed_frames(self):
        validator = schema_validator(self.schema)

        def first(op):
            return next(e["frame"] for e in self.entries if e["frame"].get("op") == op
                        or e["frame"].get("event") == op)

        def changed(frame, **body):
            return dict(frame, body={k: v for k, v in dict(frame["body"], **body).items() if v is not None})

        hello = next(e["frame"] for e in self.entries if e["frame"]["type"] == "hello")
        query = first("provider")
        transact = first("binderTransact")
        split = next(e["frame"] for e in self.entries if "split" in e["frame"].get("body", {}))
        bad = {
            "a hello naming its app pkg": {k: v for k, v in dict(hello, pkg=hello["package"]).items()
                                           if k != "package"},
            "a hello of no process": {k: v for k, v in hello.items() if k != "pid"},
            "a request of no package": {k: v for k, v in query.items() if k != "package"},
            "a request numbered 0": dict(query, id=0),
            "a request with a key the bus does not know": dict(query, priority=1),
            "a provider call of no method": changed(query, method=None),
            "a provider call of a method it has not": changed(query, method="truncate"),
            "a provider write of no bytes": changed(query, method="openFile", write=True, mode="w"),
            "a binder call with a parcel twice": changed(transact, jser="AAAA"),
            "a binder call in the retired data key": changed(transact, items=None, data="AAAA"),
            "a hello that does not speak binder-wire/1": dict(hello, speaks=["parcel-jser"]),
            "a hello of no encodings": {k: v for k, v in hello.items() if k != "speaks"},
            "a hello speaking an encoding there is not": dict(hello, speaks=["binder-wire/1", "parcel-xml"]),
            "a binder call with no parcel": changed(transact, items=None),
            "a split with no partner": dict(split, body=dict(split["body"], split={
                k: v for k, v in split["body"]["split"].items() if k != "partner"})),
            "a clip of no time": changed(first("clipboard"), time=None),
            "a service started by a marshalled intent": changed(first("serviceStart"), intent="AAAA"),
            "an intent extra of no tag": changed(first("serviceStart"), intent={"extras": {"n": 1}}),
            "an intent extra of a tag there is not": changed(first("serviceStart"), intent={"extras": {"n": ["q", 1]}}),
            "a clip of no items": changed(first("clipboard"), clip={"mimeTypes": [], "items": []}),
            "content values holding a bundle": changed(query, method="insert", values={"x": ["bundle", {}]}),
            "a parcelable of no class": changed(first("complicationData"), data={"items": []}),
            "a setting of a table there is not": changed(first("setting"), table="private"),
            "a reply both answered and failed":
                {"type": "reply", "from": "a", "to": "b", "id": 1, "body": {}, "error": {"code": -5, "message": "x"}},
            "a bye written by an app": dict(hello, type="bye"),
        }
        for why, frame in bad.items():
            with self.subTest(why):
                self.assertFalse(validator.is_valid(frame), why)
        for op, why, body in [
            ("pendingSend", "a send that was not cancelled after all", {"canceled": False}),
            ("provider", "a provider answer of two results", {"count": 1, "uri": "content://a/1"}),
            ("binderTransact", "a binder answer in both forms", {"jser": "AAAA", "items": []}),
            ("orderedDeliver", "an ordered step that does not say whether it aborted",
             {"code": 0, "data": None, "extras": None}),
            ("processExit", "an answer to an exit", {}),
        ]:
            with self.subTest(why):
                self.assertFalse(self.reply_validator(op).is_valid(body), why)


class SimSysuiTest(unittest.TestCase):
    """sim-sysui/1: the device's notifications, between each app and the world (SIMULATOR_SYSUI_WORLD.md)."""

    def setUp(self):
        self.schema = load("sim-sysui.schema.json")
        self.ops = self.schema["$defs"]["ops"]
        self.entries = transcript("sim-sysui.jsonl")

    def test_each_op_is_listed_and_bound_to_its_direction(self):
        listed = self.schema["$defs"]["request"]["properties"]["op"]["enum"]
        self.assertEqual(set(listed), set(self.ops))
        bound = {}
        envelope, *rules = self.schema["$defs"]["request"]["allOf"]
        self.assertEqual(envelope["$ref"], DEVICE_BUS + "#/$defs/frames/request")
        for rule in rules:
            op = rule["if"]["properties"]["op"]["const"]
            then = rule["then"]["properties"]
            self.assertEqual(then["body"]["$ref"], "#/$defs/ops/%s/request" % op)
            sides = [side for side in ("to", "from") if side in then]
            # notificationAct goes app → world, then the same body world → the owning app.
            bound[op] = sides[0] if sides else "both"
            if sides:
                self.assertEqual(then[bound[op]], {"const": "android"}, op)
        self.assertEqual(set(bound), set(self.ops))
        for name, op in self.ops.items():
            self.assertIn("description", op, name)
            if bound[name] == "both":
                self.assertEqual(op["x-to"], "world", name)
                self.assertEqual((op["x-from"], op["x-forwarded-to"]), ("app", "app"), name)
            elif bound[name] == "from":
                # pendingIntentRun: the world asks a record's creator.
                self.assertEqual((op["x-from"], op["x-to"]), ("world", "app"), name)
            else:
                self.assertEqual(op["x-to"], "world", name)
                self.assertIn(op["x-from"], ("app", "any"), name)

    def test_an_act_reaches_its_owner_unchanged(self):
        acts = [e["frame"] for e in self.entries
                if e["op"] == "notificationAct" and e["frame"]["type"] == "request"]
        sent = [f["body"] for f in acts if f["to"] == "android"]
        forwarded = [f for f in acts if f["from"] == "android"]
        self.assertTrue(forwarded)
        for f in forwarded:
            self.assertIn(f["body"], sent)
            self.assertEqual(f["to"], f["body"]["package"])

    def test_the_transcript_asks_and_answers_every_op(self):
        asked = {e["op"] for e in self.entries if e["frame"]["type"] == "request"}
        answered = {e["op"] for e in self.entries if e["frame"]["type"] == "reply"}
        self.assertEqual(asked, set(self.ops))
        self.assertEqual(answered, set(self.ops))
        open_ids = {}
        for e in self.entries:
            frame = e["frame"]
            if frame["type"] == "broadcast":  # the world's notificationsChanged, deviceStateChanged
                self.assertEqual((frame["from"], frame["event"]), ("android", e["op"]), e["note"])
                continue
            if frame["type"] == "bye":  # the hub's: a process left
                self.assertEqual(e["op"], "bye", e["note"])
                continue
            if frame["type"] == "request":
                self.assertEqual(frame["op"], e["op"])
                open_ids[frame["id"]] = (frame["from"], frame["to"], e["op"])
            else:
                asker, asked_of, op = open_ids.pop(frame["id"])
                self.assertEqual((frame["to"], frame["from"], op), (asker, asked_of, e["op"]), e["note"])
        self.assertEqual(open_ids, {})

    def validator(self, schema):
        return schema_validator(schema)

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_is_a_json_schema_and_the_transcript_validates(self):
        jsonschema.Draft202012Validator.check_schema(self.schema)
        validator = self.validator(self.schema)
        for entry in self.entries:
            with self.subTest(entry["note"]):
                validator.validate(entry["frame"])
                if entry["frame"]["type"] == "reply" and "body" in entry["frame"]:
                    self.reply_validator(entry["op"]).validate(entry["frame"]["body"])

    def reply_validator(self, op):
        return self.validator(
            {"$id": self.schema["$id"], "$ref": "#/$defs/ops/%s/reply" % op, "$defs": self.schema["$defs"]})

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_refuses_malformed_frames(self):
        validator = self.validator(self.schema)
        post = next(e["frame"] for e in self.entries if e["op"] == "notificationPost")
        act = next(e["frame"] for e in self.entries if e["op"] == "notificationAct")
        refused = next(e["frame"] for e in self.entries
                       if e["frame"]["type"] == "reply" and "error" in e["frame"])
        event = next(e["frame"] for e in self.entries if e["frame"]["type"] == "broadcast")
        record = next(e["frame"] for e in self.entries if e["op"] == "pendingIntentRecord")
        run = next(e["frame"] for e in self.entries if e["op"] == "pendingIntentRun")
        send = next(e["frame"] for e in self.entries if e["op"] == "pendingIntentSend")
        state_set = next(e["frame"] for e in self.entries
                         if e["op"] == "deviceStateSet" and "clock" in e["frame"]["body"])
        state_changed = next(e["frame"] for e in self.entries if e["op"] == "deviceStateChanged")
        battery = state_changed["body"]["battery"]
        clock = state_changed["body"]["clock"]

        def changed(frame, **body):
            frame = json.loads(json.dumps(frame))
            for k, v in body.items():
                if v is None:
                    frame["body"].pop(k, None)
                else:
                    frame["body"][k] = v
            return frame

        config = next(e["frame"] for e in self.entries
                      if e["op"] == "bridgingConfig" and e["frame"]["type"] == "request")
        hidden = changed(post, shown=False)
        drawn = changed(post)
        drawn["body"]["views"]["collapsed"]["dropped"] = 3
        backwards = json.loads(json.dumps(post))
        backwards["from"], backwards["to"] = "android", post["from"]
        numbered_0 = json.loads(json.dumps(post))
        numbered_0["id"] = 0
        bad = {
            "a post from the world": backwards,
            "a request numbered 0": numbered_0,
            "a hidden notification without its reason": hidden,
            "views that dropped ops": drawn,
            "a post without its intents": changed(post, contentIntent=None),
            "an unknown op": dict(post, op="notificationExplode"),
            "a list that asks for anything": dict(post, op="notificationList", body={"views": True}),
            "a reply with both text and a choice":
                changed(act, act="reply", action=0, text="Yes", choice="No"),
            "a reply with neither": changed(act, act="reply", action=0),
            "an action without its index": changed(act, act="action"),
            "a tap with an action's index": changed(act, action=0),
            "a tap with text": changed(act, text="hi"),
            "a tap from Clear all": changed(act, clearAll=True),
            "an unknown act": changed(act, act="snooze"),
            "a click without its target": changed(act, act="click", view="expanded"),
            "a click without its card": changed(act, act="click", click=0),
            "a click on a card it has not": changed(act, act="click", view="peek", click=0),
            "a tap with a click's target": changed(act, view="expanded", click=0),
            "a post naming a token, not a record":
                changed(post, contentIntent={"owner": post["from"], "life": "9a0b", "id": 1}),
            "a record of no kind": dict(record, body=dict(record["body"], kind="alarm")),
            "a record without its intents": dict(record, body=dict(record["body"], intents=[])),
            "a record whose intent has an untagged extra":
                dict(record, body=dict(record["body"], intents=[{"extras": {"build": 1042}}])),
            "a record whose extra's value is not its tag's":
                dict(record, body=dict(record["body"], intents=[{"extras": {"build": ["i", "x"]}}])),
            "a record from the world": dict(record, **{"from": "android", "to": record["from"]}),
            "a run asked by an app": dict(run, **{"from": record["from"], "to": "android"}),
            "a send with no record": dict(send, body={"code": 1}),
            "a broadcast from an app": dict(event, **{"from": post["from"]}),
            "a broadcast of an unknown event": dict(event, event="notificationsExploded"),
            "a notificationsChanged with a body": dict(event, body={"package": post["from"]}),
            "a set of no part": dict(state_set, body={}),
            "a set of a part the world does not keep": dict(state_set, body={"volume": {"music": 3}}),
            "a battery past full": dict(state_set, body={"battery": dict(battery, level=101)}),
            "a battery missing a field": dict(state_set, body={"battery": {"level": 50}}),
            "a set clock without the host's time it was read at":
                dict(state_set, body={"clock": dict(clock, wallMillis=1900000000000)}),
            "a set to an app": dict(state_set, to=post["from"]),
            "a device state change from nobody":
                dict(state_changed, body={k: v for k, v in state_changed["body"].items() if k != "by"}),
            "a device state change of nothing":
                dict(state_changed, body={"by": post["from"], "version": 1}),
            "a bridging config that does not say whether": changed(config, enabled=None),
            "a bridging config of something else": changed(config, alarms=True),
            "a bridging config to an app": dict(config, to=post["from"]),
            "an act on a bridged notification of no node": changed(act, node=""),
            "a device state change without its version":
                dict(state_changed, body={k: v for k, v in state_changed["body"].items() if k != "version"}),
            "a reply that is both an answer and an error":
                dict(refused, body={"started": "activity"}),
            "a reply of neither an answer nor an error":
                {k: v for k, v in refused.items() if k != "error"},
            "an error as the text it was": dict(refused, error="99 is ongoing"),
            "an error of no code": dict(refused, error={"message": "99 is ongoing"}),
            "an error of a code no binder has": dict(refused, error={"code": 7, "message": "x"}),
        }
        for why, frame in bad.items():
            with self.subTest(why):
                self.assertFalse(validator.is_valid(frame), why)
        answers = self.reply_validator("notificationAct")
        for why, body in {
            "an act answer that started what is not a kind": {"started": "rocket"},
        }.items():
            with self.subTest(why):
                self.assertFalse(answers.is_valid(body), why)
        state = self.reply_validator("deviceState")
        with self.subTest("a device state without its version"):
            self.assertFalse(state.is_valid({}))
        runs = self.reply_validator("pendingIntentRun")
        for why, body in {
            "a run that both started and was cancelled": {"started": "activity", "canceled": True},
            "a run that started a foreground service, not a service": {"started": "foregroundService"},
        }.items():
            with self.subTest(why):
                self.assertFalse(runs.is_valid(body), why)

    def test_each_device_state_part_is_what_the_code_writes(self):
        parts = {
            "battery": (("DeviceState.java",), "JSONObject batteryPart()"),
            "network": (("NetworkSim.java",), "JSONObject devicePart()"),
            "clock": (("DeviceClock.java",), "JSONObject part()"),
        }
        for name, (path, start) in parts.items():
            with self.subTest(name):
                code = source(*CORE, *path)
                body = code[code.index(start):]
                body = body[: body.index("\n  }\n")]
                written = set(re.findall(r'\.put\("(\w+)"', body))
                self.assertEqual(written, set(self.schema["$defs"][name]["properties"]), name)

    def test_a_post_carries_what_the_notification_command_describes(self):
        code = source(*CORE, "NotificationStream.java")
        item = code[code.index("JSONObject describe(Item item"):]
        item = item[: item.index("\n  }\n")]
        described = set(re.findall(r'json\.put\("(\w+)"', item)) - {"state"}
        self.assertGreater(len(described), 15)
        post = self.ops["notificationPost"]["request"]["properties"]
        self.assertEqual(described - set(post), set())
        action = code[code.index("JSONObject describe(Notification.Action"):]
        action = action[: action.index("\n  }\n")]
        remote = self.schema["$defs"]["remoteInput"]["properties"]
        self.assertEqual(set(re.findall(r'\.put\("(\w+)"', action)) - {"title", "remoteInputs"},
                         set(remote))
        self.assertLessEqual({"title", "remoteInputs"}, set(self.schema["$defs"]["action"]["properties"]))



class LaunchManifestTest(unittest.TestCase):
    """sim-launch/1: the example document LaunchManifestTest compares its own against."""

    def setUp(self):
        if jsonschema is None:
            self.skipTest("jsonschema is not installed")
        self.schema = load("sim-launch.schema.json")

    def example(self):
        with open(os.path.join(HERE, "wire", "sim-launch.json"), encoding="utf-8") as f:
            return json.load(f)

    def test_it_is_a_json_schema_and_the_example_validates(self):
        jsonschema.Draft202012Validator.check_schema(self.schema)
        jsonschema.Draft202012Validator(self.schema).validate(self.example())
        alone = {"protocol": "sim-launch/1", "address": "a", "package": "a", "device": "watch"}
        jsonschema.Draft202012Validator(self.schema).validate(alone)

    def test_it_refuses_malformed_documents(self):
        validator = jsonschema.Draft202012Validator(self.schema)
        bad = [
            {**self.example(), "protocol": "sim-launch/2"},
            {k: v for k, v in self.example().items() if k != "device"},
            {**self.example(), "extra": 1},
            {**self.example(), "bus": {"peers": []}},
            {**self.example(), "processes": {"all": "com.example.mail", "data": "/d"}},
        ]
        for doc in bad:
            self.assertFalse(validator.is_valid(doc), doc)


if __name__ == "__main__":
    unittest.main()
