#!/usr/bin/env python3
"""What check.sh runs: check.py APKSIM PLUGIN PLAYER APK FACES COMPILED OUT_DIR.

samples/facepush asks androidx's Watch Face Push for everything it has: the errors of each call, and a face that is
added, made the watch's, updated while it is shown and removed. Then the same without a player: only the picture is
missing."""
import os
import pathlib
import shutil
import socket
import struct
import subprocess
import sys
import time
import zipfile
import zlib

APKSIM, PLUGIN, PLAYER, APK = sys.argv[1:5]
FACES, COMPILED, OUT = (pathlib.Path(a) for a in sys.argv[5:8])
FACE = "ee.schimke.composeai.samples.facepush.watchfacepush.dot"
STRANGER = "ee.schimke.composeai.samples.elsewhere.watchfacepush.dot"
failed = 0


def check(what, right, got=""):
    global failed
    failed += not right
    print(("ok   " if right else "FAIL ") + what + ("" if right else f": {str(got)[:1500]}"), flush=True)


def corner(png):
    """The colour a quarter in from the top of the middle column: the face's ground."""
    data = png.read_bytes()
    at, packed = 8, b""
    while at < len(data):
        size, kind = struct.unpack(">I4s", data[at:at + 8])
        body = data[at + 8:at + 8 + size]
        if kind == b"IHDR":
            width, height, depth, colour = struct.unpack(">IIBB", body[:10])
        packed += body if kind == b"IDAT" else b""
        at += 12 + size
    pixel = {2: 3, 6: 4}[colour] * depth // 8
    raw, row = zlib.decompress(packed), bytearray(width * pixel)
    step = width * pixel + 1
    for y in range(height // 4 + 1):
        how, line = raw[y * step], bytearray(raw[y * step + 1:(y + 1) * step])
        for x in range(len(line)):
            a, b = line[x - pixel] if x >= pixel else 0, row[x]
            c = row[x - pixel] if x >= pixel else 0
            p = a + b - c
            paeth = min((abs(p - a), 0, a), (abs(p - b), 1, b), (abs(p - c), 2, c))[2]
            line[x] = (line[x] + (0, a, b, (a + b) // 2, paeth)[how]) & 255
        row = line
    return tuple(row[width // 2 * pixel:width // 2 * pixel + 3])


class Watch:
    def __init__(self, name, *options):
        self.log = OUT / f"{name}.log"
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        self.app = subprocess.Popen(
            [APKSIM, "--headless", "--fresh", "--data-slots", "facepush", "--device", "watch", "--permissions", "grant",
             "--plugin", PLUGIN, *options, "--control", str(port), APK],
            stdout=open(self.log, "w"), stderr=subprocess.STDOUT, env={**os.environ, "APKSIM_LOGCAT": "1"})
        for _ in range(480):
            try:
                self.control = socket.create_connection(("127.0.0.1", port), 1)
                break
            except OSError:
                if self.app.poll() is not None:
                    sys.exit(f"watch-face-push check: the app never answered: {self.log.read_text()[-2000:]}")
                time.sleep(0.25)
        self.control.settimeout(60)
        self.lines = self.control.makefile("rw", encoding="utf-8", newline="\n")
        for _ in range(300):  # What the app asks as it starts, and its activity after that.
            if len(self.told()) > 1:
                break
            time.sleep(0.1)

    def said(self, command):
        self.lines.write(command + "\n")
        self.lines.flush()
        return self.lines.readline().rstrip("\n")

    def asks(self, op, **values):
        """What the app says of it, which is in front again for that."""
        before = self.told()
        self.said(f"open facepush:{op}?" + "&".join(f"{k}={v}" for k, v in values.items()))
        for _ in range(300):
            now = self.told()
            if len(now) > len(before):
                return now[len(before)]
            time.sleep(0.1)
        return "no answer"

    def told(self):
        return [line.split("FacePush: ", 1)[1] for line in self.log.read_text().splitlines() if "FacePush: " in line]

    def quit(self):
        self.said("quit")
        self.app.wait(20)


def apks():
    made = {}
    for name in ("first", "second", "stranger"):
        made[name] = OUT / f"{name}.apk"
        shutil.copy(FACES / name / "debug" / f"pushedface-{name}-debug.apk", made[name])
        with zipfile.ZipFile(made[name], "a") as zip:
            for file in sorted((COMPILED / name).glob("*")):
                zip.write(file, file.name)
    made["code"] = OUT / "code.apk"
    shutil.copy(made["first"], made["code"])
    with zipfile.ZipFile(made["code"], "a") as zip:
        zip.writestr("classes.dex", b"dex\n035\0")
    made["text"] = OUT / "text.apk"
    made["text"].write_text("no APK")
    return made


def main():
    face = apks()
    watch = Watch("player", "--plugin", PLAYER)
    first, second = f"slot-1 {FACE} 1 [green]", f"slot-1 {FACE} 2 [blue]"

    def expect(what, want, op, **values):
        got = watch.asks(op, **values)
        check(what, got == f"{op}: {want}", got)

    check("as the app starts", "start: false" in watch.told(), watch.told())
    expect("no face at first", "[], 1 free", "list")
    expect("no token", "AddWatchFaceException 6", "add", apk=face["first"])
    expect("a token that says it is invalid", "AddWatchFaceException 6", "add", apk=face["first"], token="invalid")
    expect("no APK", "AddWatchFaceException 4", "add", apk=face["text"], token="t")
    expect("a face with code", "AddWatchFaceException 2", "add", apk=face["code"], token="t")
    expect("a package that is not the app's to push", "AddWatchFaceException 3", "add", apk=face["stranger"], token="t")
    expect("still none", "[], 1 free", "list")
    expect("a face is added", first, "add", apk=face["first"], token="t")
    expect("a second one has no slot", "AddWatchFaceException 5", "add", apk=face["second"], token="t")
    expect("it is listed", f"[{first}], 0 free", "list")
    expect("it is not the watch's yet", "false", "active", face=FACE)
    expect("another app's face is not told of", "IsWatchFaceActiveException 2", "active", face="com.example.watchfacepush.a")
    expect("a slot that is not there", "SetWatchFaceAsActiveException 3", "activate", slot="slot-9")

    def shows(what, colour):
        for _ in range(100):
            if watch.said("watchface").startswith(f"{FACE} shown"):
                break
            time.sleep(0.1)
        picture = OUT / f"{what.replace(' ', '-')}.png"
        for _ in range(20):
            watch.said(f"shot {picture}")
            if corner(picture) == colour:
                break
            time.sleep(0.2)
        check(f"{what}: on the watch", corner(picture) == colour, (watch.said("watchface"), corner(picture)))

    expect("it is made the watch's", "done", "activate", slot="slot-1")
    shows("the first version", (0x00, 0xC8, 0x53))
    expect("it is the watch's", "true", "active", face=FACE)
    expect("a second time is one too many", "SetWatchFaceAsActiveException 2", "activate", slot="slot-1")
    expect("an update of a slot that is not there", "UpdateWatchFaceException 5", "update", slot="slot-9", apk=face["second"], token="t")
    expect("an update with code", "UpdateWatchFaceException 2", "update", slot="slot-1", apk=face["code"], token="t")
    expect("it is updated", second, "update", slot="slot-1", apk=face["second"], token="t")
    shows("the second version", (0x29, 0x62, 0xFF))
    got = watch.said("facepush")
    check("the facepush command", got == f"1 of 1: slot-1 {FACE} 2 active", got)
    expect("a removal of a slot that is not there", "RemoveWatchFaceException 2", "remove", slot="slot-9")
    expect("it is removed", "done", "remove", slot="slot-1")
    got = watch.said("watchface")
    check("it is off the watch", got == "no watch face", got)
    expect("it is not the watch's any more", "false", "active", face=FACE)
    expect("its slot is free", "[], 1 free", "list")
    watch.quit()

    # With the watch's own home screen the wearer's face stays the watch's while the app is in front.
    watch = Watch("wearer", "--launcher", "--plugin", PLAYER, "--jvm",
                  f"-Dcomposeai.simulator.dwfDir={COMPILED / 'stranger'}")

    def named(what, package):
        got = watch.said("watchface")
        check(what, got.startswith(package + " "), got)

    expect("with a home screen: a face is added", first, "add", apk=face["first"], token="t")
    expect("with a home screen: it is made the watch's", "done", "activate", slot="slot-1")
    expect("with a home screen: it is the watch's", "true", "active", face=FACE)
    watch.said(f"watchface show {face['stranger']}")
    expect("the wearer picks another: the app's is not the watch's", "false", "active", face=FACE)
    expect("the app's is updated behind it", second, "update", slot="slot-1", apk=face["second"], token="t")
    named("the wearer's stays", STRANGER)
    watch.said(f"watchface show {face['second']}")
    expect("the wearer picks the app's again", "true", "active", face=FACE)
    expect("the app's is updated, as the watch's", first, "update", slot="slot-1", apk=face["first"], token="t")
    named("the app's stays", FACE)
    expect("the app's is removed", "done", "remove", slot="slot-1")
    got = watch.said("watchface")
    check("the watch has its own again", got == "no watch face", got)
    watch.quit()

    watch = Watch("alone", "--plugin-opt", "watch-face-push.slots=2")
    expect("two slots, as asked for", "[], 2 free", "list")
    expect("without a player: a face is added", first, "add", apk=face["first"], token="t")
    expect("without a player: it is made the watch's", "done", "activate", slot="slot-1")
    expect("without a player: it is the watch's", "true", "active", face=FACE)
    watch.quit()
    check("without a player: the log says that it is not shown", "is not shown: error: a face in the Watch Face Format" in watch.log.read_text())
    if failed:
        sys.exit(f"watch-face-push check: {failed} failed; the logs are in {OUT}")
    print("watch-face-push check: passed")


main()
