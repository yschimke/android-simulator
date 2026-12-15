#!/usr/bin/env python3
"""A minimal sim-transport/1 hub stand-in for the apksim spike.

Listens on loopback TCP (--port, 0 = any) and/or a Unix socket (--unix). With --relay-only it only relays,
like DataLayerHub, so a Robolectric simulator and an apksim app can talk through it. Frames are an int32
big-endian length then UTF-8 JSON. Every frame is printed; a hello is answered with a hello
(reply=true) and then one Data Layer message (path /spike/ping), as a Robolectric peer would.
Frames are also relayed to the other connections, as DataLayerHub does.
"""
import argparse, json, os, socket, struct, sys, threading

conns = []
RELAY_ONLY = False
lock = threading.Lock()


def send(sock, obj):
    b = json.dumps(obj, separators=(",", ":")).encode()
    sock.sendall(struct.pack(">i", len(b)) + b)


def read(sock):
    head = b""
    while len(head) < 4:
        chunk = sock.recv(4 - len(head))
        if not chunk:
            return None
        head += chunk
    (n,) = struct.unpack(">i", head)
    body = b""
    while len(body) < n:
        chunk = sock.recv(n - len(body))
        if not chunk:
            return None
        body += chunk
    return json.loads(body)


def serve(sock, label):
    with lock:
        conns.append(sock)
    try:
        while True:
            try:
                frame = read(sock)
            except OSError:
                frame = None
            if frame is None:
                break
            print(f"[{label}] <- {json.dumps(frame)}", flush=True)
            with lock:
                for other in conns:
                    if other is not sock:
                        try:
                            send(other, frame)
                        except OSError:
                            pass
            if not RELAY_ONLY and frame.get("type") == "hello" and not frame.get("reply"):
                me = "robolectric-standin"
                send(sock, {"type": "hello", "from": me, "to": frame.get("from"), "name": "Stand-in",
                            "package": frame.get("package"), "capabilities": ["standin"],
                            "reply": True, "internet": True, "bluetooth": True})
                send(sock, {"type": "message", "from": me, "to": frame.get("from"),
                            "package": frame.get("package"), "path": "/spike/ping", "data": "cGluZw=="})
                print(f"[{label}] -> hello(reply) + message /spike/ping", flush=True)
    finally:
        with lock:
            conns.remove(sock)
        print(f"[{label}] closed", flush=True)


def accept(server, label):
    while True:
        s, _ = server.accept()
        threading.Thread(target=serve, args=(s, label), daemon=True).start()


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int)
    p.add_argument("--unix")
    p.add_argument("--relay-only", action="store_true", help="relay frames between peers, no stand-in replies")
    a = p.parse_args()
    global RELAY_ONLY
    RELAY_ONLY = a.relay_only
    threads = []
    if a.port is not None:
        t = socket.socket()
        t.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        t.bind(("127.0.0.1", a.port)); t.listen()
        print(f"tcp 127.0.0.1:{t.getsockname()[1]}", flush=True)
        threads.append(threading.Thread(target=accept, args=(t, "tcp"), daemon=True))
    if a.unix:
        if os.path.exists(a.unix):
            os.unlink(a.unix)
        u = socket.socket(socket.AF_UNIX)
        u.bind(a.unix); u.listen()
        print(f"unix {a.unix}", flush=True)
        threads.append(threading.Thread(target=accept, args=(u, "unix"), daemon=True))
    for t in threads:
        t.start()
    threading.Event().wait()


if __name__ == "__main__":
    sys.exit(main())
