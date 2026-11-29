"""Checks the shared fixtures: each validates against the state schema, its includes, peers and
services point at files that exist, and the peers' protocol code answers as documented.

    python3 -m unittest discover -s fixtures -p 'test_*.py'

The schema check needs PyYAML and jsonschema, and is skipped without them.
"""

import importlib.util
import json
import os
import select
import struct
import subprocess
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
SCHEMA = os.path.join(ROOT, "docs", "schema", "android-simulator-state.schema.json")
sys.path.insert(0, os.path.join(HERE, "peers"))

try:
    import jsonschema
    import yaml
except ImportError:  # pragma: no cover
    jsonschema = yaml = None


def fixture_files():
    for directory, _, names in os.walk(HERE):
        for name in sorted(names):
            if not name.endswith((".yaml", ".yml", ".json")):
                continue
            path = os.path.join(directory, name)
            with open(path) as f:
                if "android-simulator-state/v1" in f.read():
                    yield path


def load_peer(name):
    spec = importlib.util.spec_from_file_location(name, os.path.join(HERE, "peers", name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def as_list(value):
    return value if isinstance(value, list) else [value]


@unittest.skipIf(yaml is None, "needs PyYAML and jsonschema")
class FixtureFilesTest(unittest.TestCase):
    def setUp(self):
        with open(SCHEMA) as f:
            self.validator = jsonschema.Draft202012Validator(json.load(f))
        self.files = list(fixture_files())

    def test_there_is_a_fixture_for_each_setup(self):
        names = {os.path.relpath(p, HERE) for p in self.files}
        for expected in (
            "headphones.yaml",
            "nordic-uart.yaml",
            "paired-watch.yaml",
            "google-signin.yaml",
            "oauth/script.yaml",
            "oauth/host.yaml",
            "oauth/device.yaml",
            "home-assistant/instance.yaml",
            "home-assistant/sign-in.yaml",
        ):
            self.assertIn(expected, names)

    def test_each_fixture_matches_the_schema_and_its_files_exist(self):
        for path in self.files:
            with self.subTest(fixture=os.path.relpath(path, HERE)):
                with open(path) as f:
                    doc = yaml.safe_load(f)
                errors = [e.message for e in self.validator.iter_errors(doc)]
                self.assertEqual([], errors)
                base = os.path.dirname(path)
                for include in as_list(doc.get("include", [])):
                    self.assertTrue(os.path.isfile(os.path.join(base, include)), include)
                for entry in as_list(doc.get("peer", [])) + doc.get("services", []):
                    workdir = os.path.join(base, entry.get("dir", "."))
                    self.assertTrue(os.path.isdir(workdir), workdir)
                    steps = [entry.get("command")] + entry.get("setup", [])
                    for argv in steps:
                        if isinstance(argv, list) and argv[0] == "python3":
                            self.assertTrue(os.path.isfile(os.path.join(workdir, argv[1])), argv)


class OpenSwimHeadsetTest(unittest.TestCase):
    def setUp(self):
        self.headset = load_peer("openswim_headset")

    def request(self, *words):
        payload = struct.pack("<%dI" % len(words), *words)
        return self.headset.frame(payload, type_=1, seed=0x86F7)

    def test_a_request_is_acknowledged_with_its_command_id(self):
        set_mode = self.request(1, 36, 2, 4, 1, 3, 4, 0x25, 4, 4, 1)
        reply = self.headset.answer(set_mode)
        self.assertEqual(b"\xa5\x5a", reply[:2])
        length, type_, payload_length, crc = struct.unpack_from("<HIHH", reply, 2)
        payload = reply[12:]
        self.assertEqual((0x101, len(payload), len(payload) + 4), (type_, payload_length, length))
        self.assertEqual(self.headset.crc16(payload, 0x7649), crc)
        self.assertEqual(0x8025, struct.unpack("<10I", payload)[7])

    def test_frames_split_across_writes_and_run_together_are_parsed(self):
        a = self.request(1, 32, 2, 4, 1, 3, 4, 3, 4, 0)
        b = self.request(1, 32, 2, 4, 1, 3, 4, 4, 4, 0)
        frames, rest = self.headset.split(a + b[:7])
        self.assertEqual([a], frames)
        frames, rest = self.headset.split(rest + b[7:])
        self.assertEqual(([b], b""), (frames, rest))

    def test_a_frame_split_at_any_byte_is_parsed_once(self):
        request = self.request(1, 36, 2, 4, 1, 3, 4, 0x0A, 4, 4, 8)
        stream = b"\x00" + request  # a stray byte first, as after a dropped write
        for cut in range(1, len(stream)):
            with self.subTest(cut=cut):
                first, rest = self.headset.split(stream[:cut])
                second, rest = self.headset.split(rest + stream[cut:])
                self.assertEqual(([request], b""), (first + second, rest))


class OAuthBrowserTest(unittest.TestCase):
    def setUp(self):
        self.oauth = load_peer("oauth_browser")

    def test_a_server_it_cannot_sign_in_to_is_declined_with_the_state(self):
        url = (
            "https://accounts.google.com/o/oauth2/v2/auth?response_type=code&client_id=abc"
            "&redirect_uri=com.example%3A%2Foauth2redirect&state=xyz&code_challenge=c"
        )
        self.assertEqual(
            {"url": "com.example:/oauth2redirect?error=access_denied&state=xyz"},
            self.oauth.outcome(url),
        )

    def test_a_page_that_is_not_an_authorization_request_is_backed_out_of(self):
        self.assertEqual({"cancel": True}, self.oauth.outcome("https://example.com/help"))

    def test_a_redirect_keeps_its_own_query(self):
        self.assertEqual(
            "rcha://auth-callback?a=1&code=c&state=s",
            self.oauth.with_query("rcha://auth-callback?a=1", code="c", state="s"),
        )

    def test_a_page_opened_before_the_peer_listens_is_still_answered(self):
        # The open event is on the peer's stdin, read and dispatched, before attach() registers.
        script = (
            "import sys, time; sys.path.insert(0, sys.argv[1]); import _client, oauth_browser;"
            "from android_simulator import Simulator; sim = Simulator.peer();"
            "deadline = time.time() + 10\n"
            "while not sim.events and time.time() < deadline: time.sleep(0.05)\n"
            "oauth_browser.attach(sim); sim.serve()"
        )
        peer = subprocess.Popen(
            [sys.executable, "-I", "-c", script, os.path.join(HERE, "peers")],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
            bufsize=1, env={**os.environ, "OAUTH_ANSWER": "login"},
        )
        try:
            url = (
                "https://accounts.google.com/o/oauth2/v2/auth?response_type=code&client_id=abc"
                "&redirect_uri=com.example%3A%2Foauth2redirect&state=xyz"
            )
            peer.stdin.write(json.dumps(
                {"event": "browser", "op": "open", "id": 7, "url": url, "waiting": True}) + "\n")
            peer.stdin.flush()
            ready, _, _ = select.select([peer.stdout], [], [], 15)
            self.assertTrue(ready, "the page opened before attach() was never answered")
            command = json.loads(peer.stdout.readline())
            self.assertEqual(
                ("browser", 7, "com.example:/oauth2redirect?error=access_denied&state=xyz"),
                (command["cmd"], command["answer"], command["url"]),
            )
            peer.stdin.write(json.dumps({"id": command["id"], "ok": True, "result": {}}) + "\n")
            peer.stdin.close()
            self.assertEqual(0, peer.wait(timeout=10))
            self.assertEqual("", peer.stdout.read(), "answered once")
        finally:
            if peer.poll() is None:
                peer.kill()

    def test_events_during_the_replay_wait_for_it_and_keep_their_order(self):
        import _client

        class FakeSim:
            def __init__(self, events):
                self.events, self.live = events, None

            def on(self, match, handler):
                self.live = handler

        first, second, third = ({"event": "w", "n": n} for n in (1, 2, 3))
        sim = FakeSim([first, second])
        got = []

        def handler(event):
            if event is first:
                # Mid-replay, the event thread dispatches `second` again and then a new `third`.
                sim.live(second)
                sim.live(third)
            got.append(event["n"])

        _client.on_every(sim, lambda e: e["event"] == "w", handler)
        sim.live({"event": "other"})
        fourth = {"event": "w", "n": 4}
        sim.live(fourth)
        self.assertEqual([1, 2, 3, 4], got)

    def test_the_device_alias_for_this_machine_is_mapped(self):
        self.assertEqual("http://127.0.0.1:8123", self.oauth.host_base("http://10.0.2.2:8123/auth/x"))


if __name__ == "__main__":
    unittest.main()
