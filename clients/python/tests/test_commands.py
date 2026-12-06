"""The control channel's schema and what is generated from it: the docs table and `commands.py`
are current, the schema hangs together, each command is one the simulator's code names, and a
generated method sends what its arguments say."""

import json
import os
import re
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))
sys.path.insert(0, os.path.dirname(HERE))
sys.path.insert(0, os.path.join(ROOT, "scripts"))

import control_protocol  # noqa: E402
from android_simulator import Commands, Simulator  # noqa: E402

FAKE = [sys.executable, "-I", os.path.join(HERE, "fake_simulator.py")]

try:
    import jsonschema
except ImportError:
    jsonschema = None


class SchemaTest(unittest.TestCase):
    def setUp(self):
        self.schema = control_protocol.load()
        self.commands = control_protocol.commands(self.schema)

    def test_the_docs_table_and_the_python_client_are_generated_from_it(self):
        for path, text in control_protocol.outputs(self.schema).items():
            with open(path, encoding="utf-8") as f:
                self.assertEqual(
                    f.read(), text, f"{path} is stale: run python3 scripts/control_protocol.py"
                )

    def test_each_commands_arguments_hang_together(self):
        for name, command in self.commands.items():
            props = command.get("properties", {})
            for arg in command.get("required", []):
                self.assertIn(arg, props, f"{name} requires {arg}")
            lead = command.get("x-docs-row")
            if lead:
                self.assertIn(lead, self.commands, name)
                self.assertNotIn("x-docs-row", self.commands[lead], name)
            else:
                self.assertTrue(
                    "description" in command or "x-docs-rows" in command, f"{name} undocumented"
                )
            for arg, spec in props.items():
                if "enum" in spec:
                    self.assertTrue(all(isinstance(v, str) for v in spec["enum"]), (name, arg))

    @unittest.skipIf(jsonschema is None, "needs jsonschema")
    def test_it_is_a_json_schema_that_takes_a_command_reply_and_event(self):
        jsonschema.Draft202012Validator.check_schema(self.schema)
        validator = jsonschema.Draft202012Validator(self.schema)
        validator.validate({"id": 1, "cmd": "nodeAt", "x": 1, "y": 2})
        validator.validate({"id": 1, "ok": True, "result": {}})
        validator.validate({"event": "ready", "info": {}})
        command = {"$ref": "#/$defs/commands/nodeAt", "$defs": self.schema["$defs"]}
        with self.assertRaises(jsonschema.ValidationError):
            jsonschema.Draft202012Validator(command).validate({"x": 1})

    def test_the_simulator_names_each_command(self):
        # A guard against a renamed or misspelt command: its name is a string in the code that
        # handles it (Session, its delegates, the CLI).
        names = set()
        for root, _, files in os.walk(os.path.join(ROOT, "simulator")):
            if f"{os.sep}src{os.sep}main" not in root:
                continue
            for file in files:
                if file.endswith((".java", ".kt")):
                    with open(os.path.join(root, file), encoding="utf-8", errors="replace") as f:
                        names.update(re.findall(r'"(\w+)"', f.read()))
        self.assertEqual([], [name for name in self.commands if name not in names])


class GeneratedClientTest(unittest.TestCase):
    def setUp(self):
        self.sim = Simulator(cli=FAKE)
        self.sim.wait_ready(devices=1, timeout=20)

    def tearDown(self):
        self.sim.close()

    def sent(self):
        return self.sim.cmd("log")["log"][-1]

    def test_a_method_sends_its_arguments_by_their_protocol_names(self):
        self.assertIsInstance(self.sim.commands, Commands)
        self.sim.commands.node_at(x=10, y=20)
        self.assertEqual({"cmd": "nodeAt", "x": 10, "y": 20}, self.sent())

        self.sim.commands.files(op="read", path="a.txt", from_="b", extra=True)
        self.assertEqual(
            {"cmd": "files", "op": "read", "path": "a.txt", "from": "b", "extra": True}, self.sent()
        )

    def test_a_selector_command_takes_the_selectors_keys(self):
        self.sim.commands.tap(text_contains="Sign", index=1, check=False)
        self.assertEqual({"cmd": "tap", "textContains": "Sign", "index": 1}, self.sent())

    def test_a_required_argument_is_required(self):
        with self.assertRaises(TypeError):
            self.sim.commands.node_at(x=1)


if __name__ == "__main__":
    unittest.main()
