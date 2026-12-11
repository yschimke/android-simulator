"""Checks the wire contracts between simulator hosts (docs/design/SIMULATOR_WIRE_CONTRACTS.md):
each schema is a JSON Schema, its sample transcript validates against it, frames it must refuse are
refused, and the frame types it lists are exactly the ones the simulator's code sends and reads.

    python3 -m unittest discover -s fixtures -p 'test_*.py'

The schema checks need jsonschema, and are skipped without it; the check against the code is not.
"""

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
            self.assertIn(frame.get("x-scope"), ("node", "app"), name)
            self.assertIn("description", frame, name)

    def test_the_scopes_are_the_ones_the_code_delivers_to_every_app(self):
        # DataLayerFrames.forApp: these types reach every app of the node, the rest only the
        # app of the sender's package.
        code = source("core", "src", "main", "java", "ee", "schimke", "composeai", "simulator",
                      "DataLayerFrames.java")
        body = code[code.index("static boolean forApp"):]
        body = body[: body.index("default:")]
        node_wide = set(re.findall(r'case "(\w+)":', body))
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
        self.assertEqual(read, set(self.types()), "the schema and DataLayer.receive disagree")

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
        self.assertLessEqual(sent, set(self.types()), "a frame the code sends is not in the schema")
        self.assertEqual(sent, set(self.types()), "a frame in the schema is never sent")

    def test_the_transcript_covers_every_frame(self):
        seen = {entry["frame"]["type"] for entry in transcript("wear-datalayer.jsonl")}
        self.assertEqual(seen, set(self.types()))

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_is_a_json_schema_and_the_transcript_validates(self):
        jsonschema.Draft202012Validator.check_schema(self.schema)
        validator = jsonschema.Draft202012Validator(self.schema)
        for entry in transcript("wear-datalayer.jsonl"):
            with self.subTest(entry["note"]):
                validator.validate(entry["frame"])

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_refuses_malformed_frames(self):
        validator = jsonschema.Draft202012Validator(self.schema)
        bad = {
            "no type": {"from": "phone-sim"},
            "an unknown type": {"type": "teleport", "from": "phone-sim"},
            "no sender": {"type": "network", "internet": True},
            "a message to nobody": {"type": "message", "from": "w", "path": "/p"},
            "a response with data and an error": {
                "type": "response", "from": "p", "to": "w", "requestId": 1, "data": "", "error": "x",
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
            # DataLayer.onMessage answers only a requestId other than 0.
            "a request numbered 0": {
                "type": "message", "from": "w", "to": "p", "path": "/p", "requestId": 0,
            },
        }
        for why, frame in bad.items():
            with self.subTest(why):
                self.assertFalse(validator.is_valid(frame), why)


if __name__ == "__main__":
    unittest.main()
