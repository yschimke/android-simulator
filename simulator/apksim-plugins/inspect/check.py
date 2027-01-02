#!/usr/bin/env python3
"""What check.sh runs: check.py APKSIM PLUGIN APK OUT_DIR [PRIVACY_PLUGIN], without the last one on a build with no loader for it.

A violation from before Application.onCreate and one of each kind the app makes on request, none of apksim's own; a
leaked activity and one that is not, closed and rotated, and the heap dump that has it; the theme's roles and fonts."""
import json
import pathlib
import re
import socket
import subprocess
import sys
import time

APKSIM, PLUGIN, APK, OUT = sys.argv[1:5]
PRIVACY = sys.argv[5] if len(sys.argv) > 5 else None
OURS = ("strictmode", "leaks", "theme", "app-control", "leaving", "later")
PACKAGE = "ee.schimke.composeai.samples.inspected."
SCREEN = PACKAGE + "FaultActivity"
failed = 0


def check(what, right, got=""):
    global failed
    failed += not right
    print(("ok   " if right else "FAIL ") + what + ("" if right else f": {str(got)[:1500]}"), flush=True)


def frames(violation):
    return " ".join(violation["stack"])


def main():
    out = pathlib.Path(OUT)
    log, dump = out / "runtime.log", out / "heap.hprof"
    dump.unlink(missing_ok=True)
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    app = subprocess.Popen(
        [APKSIM, "--headless", "--fresh", "--data-slots", "inspected", "--plugin", PLUGIN, "--jvm",
         "-Dcomposeai.simulator.strictMode=true", *(["--plugin", PRIVACY] if PRIVACY else []), "--control", str(port), APK], stdout=open(log, "w"), stderr=subprocess.STDOUT)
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
            sys.exit(f"inspect-check: the app never answered: {log.read_text()[-2000:]}")
        control.settimeout(60)
        lines = control.makefile("rw", encoding="utf-8", newline="\n")

        def send(command):
            if command.split()[0] in OURS:
                command = "plugin inspect " + command
            right, answer = ask(command)
            while later := re.fullmatch(r'{"later":(\d+)}', answer):
                time.sleep(0.05)
                right, answer = ask(f"plugin inspect later {later[1]}")
            return right, answer

        def ask(command):
            lines.write(f"checked {command}\n")
            lines.flush()
            how, _, answer = lines.readline().rstrip("\n").partition(" ")
            return how == "ok", answer

        def said(command):
            right, answer = send(command)
            return json.loads(answer) if right else answer

        def show(query):
            send(f"open inspected://fault?{query}")
            send("settle")

        def close():
            send("back")
            send("settle")

        def found(kind):
            return [v for v in said("strictmode")["violations"] if v["type"] == kind]

        send("settle")

        if PRIVACY:
            got = said("reads")
            check("reads: on from launch, what attachBaseContext reads included", got["on"] and [(r["api"], r["detail"]) for r in got["reads"]
                  if PACKAGE + "InspectedApp.attachBaseContext" in frames(r)] == [("Secure.getString", "android_id")], got)
        first = said("strictmode")
        check("strictmode: on from launch", first["on"], first)
        started = [v for v in first["violations"] if PACKAGE + "InspectedApp.onCreate" in frames(v)]
        check("strictmode: what Application.onCreate reads, one entry a place with its count",
              any(v["type"] == "DiskReadViolation" and v["count"] > 1 for v in started), first)
        check("strictmode: the app's place in each stack, and nothing of what runs it",
              all(PACKAGE in frames(v) and not any(own in frames(v) for own in ("org.robolectric.", "dev.apksim.", "simulator.apksim."))
                  for v in first["violations"]), first)
        check("strictmode clear", said("strictmode clear")["total"] == 0)
        show("strict=slow")
        got = found("CustomViolation")
        check("strictmode: a slow call the app names", len(got) == 1 and got[0]["count"] == 3
              and got[0]["message"] == "a slow call of the app" and got[0]["stack"][0].startswith(SCREEN + ".slow"), got)
        close()
        show("strict=context")
        got = found("IncorrectContextUseViolation")
        check("strictmode: the wrong context", len(got) == 1 and SCREEN in frames(got[0]), got)
        close()
        said("strictmode clear")
        show("strict=unclosed")
        close()
        said("leaks")  # collects garbage while a closed screen is watched
        for _ in range(20):
            got = found("LeakedClosableViolation")
            if len(got) >= 2:
                break
            show("strict=")  # something to collect again
            close()
            said("leaks")
            time.sleep(0.2)
        check("strictmode: what was never closed, by where it was opened",
              any("ParcelFileDescriptor" in frames(v) for v in got) and any("rawQuery" in frames(v) or "Cursor" in frames(v) for v in got)
              and all(SCREEN + ".unclosed" in frames(v) for v in got), got)
        show("strict=own")
        check("strictmode: says that the app set its own policies", said("strictmode").get("replaced") == ["thread", "vm"])
        check("strictmode on: takes over again", "replaced" not in said("strictmode on"))
        close()
        said("strictmode off")
        said("strictmode clear")
        show("strict=slow")
        check("strictmode off", said("strictmode") == {"on": False, "total": 0, "violations": []}, said("strictmode"))
        close()
        said("strictmode on")
        show("strict=slow")
        check("strictmode on, in a running app", len(found("CustomViolation")) == 1)

        # Rotated, so made again, then closed: two activities that nothing holds.
        send("rotate left")
        close()
        got = said("leaks")
        check("leaks: a closed screen and a rotated one are let go", got == {"retained": [], "pending": 0}, got)
        got = said(f"leaks dump {dump}")
        check("leaks dump: nothing to look for, no file", got == {"retained": 0} and not dump.exists(), got)
        show("leak=1")
        send("rotate right")
        close()
        got = said("leaks")
        check("leaks: held, and not yet late", got == {"retained": [], "pending": 2}, got)
        got = said(f"leaks dump {dump}")
        head = dump.read_bytes()[:12] if dump.exists() else b""
        check("leaks dump: waits for both, then writes",
              isinstance(got, dict) and got.get("retained") == 2 and head == b"JAVA PROFILE" and got["bytes"] == dump.stat().st_size, got)
        check("leaks dump: the class an analyzer looks for", got["watchClass"].encode().replace(b".", b"/") in dump.read_bytes(), got)
        got = said("leaks")["retained"]
        check("leaks: retained, by class", [r["className"] for r in got] == [SCREEN] * 2 and all(r["ageMs"] >= 5000 for r in got), got)
        for command, why in ((f"leaks dump {dump}", "is there already"), (f"leaks dump {out}/heap.bin", ".hprof"),
                             ("leaks dump", "usage"), ("leaks what", "usage"), ("strictmode what", "usage"), ("theme what", "usage"), ("app-control what", "usage"), ("leaving what", "usage")):
            right, answer = send(command)
            check(f"refused: {command.replace(str(out), 'DIR')}", not right and why in answer, answer)
        check("leaks dump replace", said(f"leaks dump {dump} replace")["retained"] == 2)
        check("leaks clear retained", said("leaks clear retained") == {"retained": [], "pending": 0})

        if PRIVACY:
            said("reads clear")
            show("reads=1")
            reads = said("reads")["reads"]
            got = {(r["api"], r["data"], r.get("detail"), r["count"]) for r in reads}
            check("reads: each place once, with its count, a refused one too, and nobody's data left out", got == {
                ("TelephonyManager.getLine1Number", "phone number", None, 2), ("AccountManager.getAccounts", "accounts", None, 2),
                ("ClipboardManager.getPrimaryClip", "clipboard", None, 2), ("ApplicationPackageManager.getInstalledPackages", "installed apps", None, 2),
                ("LocationManager.getLastKnownLocation", "location", None, 2),
                ("ContentResolver.query", "contacts", "content://com.android.contacts/data/phones/filter/…", 2)}, got)
            check("reads: a library's place, though it is called com.android", all(
                next(f for f in r["stack"] if not f.startswith("android.")).startswith("com.android.tracker.Tracker.") and SCREEN in frames(r)
                for r in reads), reads)
            check("reads: not the name that was asked for", "bob" not in json.dumps(reads), reads)
            close()
            check("reads off", said("reads off") == {"on": False, "reads": reads} and said("reads clear")["reads"] == [])
            show("reads=1")
            check("reads off: nothing more", said("reads")["reads"] == [], said("reads"))
            close()
            said("reads on")
            show("reads=1")
            check("reads on, in a running app", len(said("reads")["reads"]) == 6, said("reads"))
            close()
            check("refused: reads what", not send("reads what")[0])

        got = said("theme")
        theme = got["themes"][0]
        tokens = theme["resolvedTokens"]
        check("theme: Material 3's roles, as the app set them",
              theme["system"] == "material3" and tokens["colorScheme"]["primary"] == "#FF123456"
              and tokens["typography"]["bodyLarge"]["fontSizeUnit"] == "Sp" and "3.0.dp" in tokens["shapes"]["medium"], theme)
        fonts = {sample: f for f in got["fonts"]["fonts"] for sample in f["samples"]}
        check("theme: the fonts in use", "Inspected" in fonts and fonts["Typewriter"]["requestedFamily"] == "monospace"
              and fonts["Typewriter"]["weight"] == 700, fonts)
        check("ui: apksim's own parts still answer", send("ui rev")[0])
        send("quit")
        app.wait(20)
    finally:
        if app.poll() is None:
            app.kill()
        dump.unlink(missing_ok=True)  # as large as the app's heap
    print(f"inspect-check: {failed} failed" if failed else "inspect-check: ok")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
