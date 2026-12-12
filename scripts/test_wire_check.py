"""wire_check.py against the recorded transcripts in fixtures/wire: they pass, and frames that break
a contract are each reported. Needs jsonschema; skipped without it.

    python3 -m unittest discover -s scripts -p 'test_*.py'
"""

import copy
import json
import os
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import wire_check  # noqa: E402

WIRE = os.path.join(os.path.dirname(HERE), "fixtures", "wire")

try:
    import jsonschema  # noqa: F401
except ImportError:  # pragma: no cover
    jsonschema = None


def frames(name):
    with open(os.path.join(WIRE, name), encoding="utf-8") as f:
        return [json.loads(line)["frame"] for line in f if line.strip()]


def hello(node):
    return {"type": "hello", "from": node, "pid": 1, "package": node.split(":")[0],
            "speaks": ["binder-wire/1"]}


@unittest.skipIf(jsonschema is None, "needs jsonschema")
class WireCheckTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.contracts = wire_check.Contracts()

    def violations(self, recorded):
        return [message for _, _, message in wire_check.check(self.contracts, recorded)]

    def device_bus(self):
        return frames("sim-device-bus.jsonl")

    def test_the_recorded_transcripts_pass(self):
        self.assertEqual(self.violations(self.device_bus()), [])
        self.assertEqual(self.violations(frames("wear-datalayer.jsonl")), [])
        # sim-sysui.jsonl records no hellos: each node says one before it first asks, again after a bye.
        sysui, joined = [], set()
        for frame in frames("sim-sysui.jsonl"):
            if frame["type"] == "bye":
                joined.discard(frame["from"])
            elif frame["type"] == "request" and frame["from"] not in joined:
                sysui.append(hello(frame["from"]))
                joined.add(frame["from"])
            sysui.append(frame)
        self.assertEqual(self.violations(sysui), [])

    def test_it_tells_the_buses_apart(self):
        self.assertTrue(wire_check.is_device_bus(self.device_bus()))
        self.assertFalse(wire_check.is_device_bus(frames("wear-datalayer.jsonl")))

    def test_a_body_that_breaks_its_op_is_reported_where_it_breaks(self):
        recorded = self.device_bus()
        start = next(f for f in recorded if f.get("op") == "serviceStart")
        start["body"]["intent"] = "AAAA"
        found = self.violations(recorded)
        self.assertEqual(len(found), 1, found)
        self.assertTrue(found[0].startswith("body/intent: "), found[0])

    def test_a_reply_body_is_checked_against_its_op(self):
        recorded = self.device_bus()
        index = next(i for i, f in enumerate(recorded) if f.get("op") == "serviceStop")
        reply = next(f for f in recorded[index:] if f["type"] == "reply"
                     and f["id"] == recorded[index]["id"] and f["to"] == recorded[index]["from"])
        reply["body"] = {"stopped": "yes"}
        found = self.violations(recorded)
        self.assertEqual(len(found), 1, found)
        self.assertIn("serviceStop reply body", found[0])

    def test_a_request_before_its_hello_and_a_stray_reply_are_reported(self):
        recorded = self.device_bus()
        request = copy.deepcopy(next(f for f in recorded if f["type"] == "request"))
        request["from"] = "com.example.stranger"
        request["package"] = "com.example.stranger"
        stray = {"type": "reply", "from": "android", "to": "com.example.mail", "id": 999, "body": {}}
        found = self.violations(recorded + [request, stray])
        self.assertTrue(any("never said hello" in m for m in found), found)
        self.assertTrue(any("a reply to no request" in m for m in found), found)

    def test_main_exits_1_on_a_violation(self):
        import tempfile

        bad = self.device_bus()
        bad[0]["speaks"] = ["parcel-jser"]
        with tempfile.TemporaryDirectory() as tmp:
            good_log, bad_log = os.path.join(tmp, "good.jsonl"), os.path.join(tmp, "bad.jsonl")
            for path, recorded in ((good_log, self.device_bus()), (bad_log, bad)):
                with open(path, "w", encoding="utf-8") as f:
                    f.write("\n".join(json.dumps(x) for x in recorded) + "\n")
            stdout = sys.stdout
            sys.stdout = open(os.devnull, "w")
            try:
                self.assertEqual(wire_check.main([good_log]), 0)
                self.assertEqual(wire_check.main([good_log, bad_log]), 1)
            finally:
                sys.stdout.close()
                sys.stdout = stdout


if __name__ == "__main__":
    unittest.main()
