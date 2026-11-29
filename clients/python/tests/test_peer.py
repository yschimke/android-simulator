"""`Simulator.peer()`: a peer process with the simulator on the other end of its stdin and
stdout. The test plays the simulator: it sends the peer its device's events and answers its
commands."""

import json
import os
import subprocess
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
CLIENT = os.path.dirname(HERE)

PEER = r"""
import sys
sys.path.insert(0, sys.argv[1])
from android_simulator import Characteristic, GattPeripheral, Simulator
RX, TX = "6e400002-b5a3-f393-e0a9-e50e24dcca9e", "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
sim = Simulator.peer()
print("peer log line")  # stderr, not the channel
radio = GattPeripheral(sim, "c0:ff:ee:00:00:01", "Radio",
                       services={"6e400001-b5a3-f393-e0a9-e50e24dcca9e": [Characteristic(RX, "write"), Characteristic(TX, "notify")]})
radio.on_write(RX, lambda frame: [b"\x05" + frame], reply_on=TX)
radio.advertise()
sim.serve()
"""


class PeerTest(unittest.TestCase):
    def test_a_peer_answers_its_devices_writes_and_ends_with_its_stdin(self):
        peer = subprocess.Popen(
            [sys.executable, "-I", "-c", PEER, CLIENT],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1,
        )
        try:
            def command():
                return json.loads(peer.stdout.readline())

            def answer(c, result):
                peer.stdin.write(json.dumps({"id": c["id"], "ok": True, "result": result}) + "\n")
                peer.stdin.flush()

            advertise = command()
            self.assertEqual(("bluetooth", "advertise"), (advertise["cmd"], advertise["op"]))
            self.assertEqual("C0:FF:EE:00:00:01", advertise["address"])
            answer(advertise, {})
            peer.stdin.write(json.dumps({"event": "gatt", "address": "C0:FF:EE:00:00:01", "op": "write",
                                         "uuid": "6e400002-b5a3-f393-e0a9-e50e24dcca9e", "value": "0102"}) + "\n")
            peer.stdin.flush()
            notify = command()
            self.assertEqual(("bluetooth", "notify", "050102"), (notify["cmd"], notify["op"], notify["value"]))
            answer(notify, {"delivered": 1})
            peer.stdin.close()
            self.assertEqual(0, peer.wait(timeout=10))
            self.assertIn("peer log line", peer.stderr.read())
        finally:
            if peer.poll() is None:
                peer.kill()


if __name__ == "__main__":
    unittest.main()
