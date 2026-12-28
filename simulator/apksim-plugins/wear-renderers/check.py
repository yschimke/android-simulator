#!/usr/bin/env python3
"""What check.sh runs: check.py APKSIM PLUGIN APK OUT_DIR.

The sample's tile, drawn and asked again by its button and by `tile refresh`; its widgets in each container, with a label
in a tile's place; and one that the user removes. Each is drawn by the plugin, not by apksim's own tile host."""
import pathlib
import socket
import subprocess
import sys
import time

APKSIM, PLUGIN, APK, OUT = sys.argv[1:5]
failed = 0


def check(what, right, got=""):
    global failed
    failed += not right
    print(("ok   " if right else "FAIL ") + what + ("" if right else f": {str(got)[:1500]}"), flush=True)


def main():
    out = pathlib.Path(OUT)
    log = out / "runtime.log"
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    # A tile host that is not there: whatever is drawn, the plugin drew.
    app = subprocess.Popen(
        [APKSIM, "--headless", "--fresh", "--data-slots", "renderers", "--device", "watch", "--no-activity", "--permissions", "grant",
         "--plugin", PLUGIN, "--jvm", f"-Dapksim.tileHost={out}/none.apk", "--control", str(port), APK],
        stdout=open(log, "w"), stderr=subprocess.STDOUT)
    try:
        control = None
        for _ in range(480):
            try:
                control = socket.create_connection(("127.0.0.1", port), 1)
                break
            except OSError:
                if app.poll() is not None:
                    break
                time.sleep(0.25)
        if control is None:
            sys.exit(f"wear-renderers-check: the app never answered: {log.read_text()[-2000:]}")
        control.settimeout(60)
        lines = control.makefile("rw", encoding="utf-8", newline="\n")

        def said(command):
            lines.write(command + "\n")
            lines.flush()
            return lines.readline().rstrip("\n")

        def seen(text):
            got = said(f"wait until textContains={text} present 20000")
            return got.startswith("ok"), got

        def shows(what, tile, *texts):
            got = said(f"tile show {tile}")
            check(f"{what}: shown", got.startswith("ok "), got)
            for text in texts:
                check(f"{what}: has “{text}”", *seen(text))
            got = said("tile")
            check(f"{what}: drawn by the plugin", "shown by android-simulator requests=1" in got, got)
            said("settle")
            check(f"{what}: a picture", said(f"shot {out}/{what.replace(' ', '-')}.png").startswith("ok"))

        def requests(count):
            for _ in range(50):
                got = said("tile")
                if f"requests={count}" in got:
                    break
                time.sleep(0.1)
            return f"shown by android-simulator requests={count}" in got, got

        shows("a tile", "TasksTile", "Buy milk", "Open")
        said("tap-text Open")
        check("a tile: its button has it asked again", *requests(2))
        said("tile refresh")
        check("a tile: asked again by tile refresh", *requests(3))
        shows("a large widget", "NextTaskWidget large", "Buy milk")
        shows("a widget in a tile's place", "NextTaskWidget tile", "Next task", "Buy milk")
        shows("a small widget", "ProgressWidget", "3 of 7 done")
        said("tile remove")
        said("tile remove TasksTile")  # not on the screen
        got = said("tile")
        check("nothing is left after tile remove", "android-simulator" not in got, got)
        said("quit")
        app.wait(20)
        text = log.read_text()
        check("no failure in the log", "wear-renderers:" not in text and "compose-preview launch:" not in text and app.returncode == 0,
              f"exit {app.returncode}: {text[-1500:]}")
    finally:
        if app.poll() is None:
            app.kill()
    sys.exit(1 if failed else 0)


main()
