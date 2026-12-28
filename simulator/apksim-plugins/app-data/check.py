#!/usr/bin/env python3
"""What check.sh runs: check.py APKSIM PLUGIN APK OUT_DIR.

With data written before the app starts. A database file nobody has open, one that is no database, one the app has open
and one in memory: listed, read, refused without `write`, changed; one that the app holds a transaction on, asked while
it does. Preferences: read, set by type, removed and cleared, in the file and to the app's listener. A Preferences
DataStore with each type. A provider's rows, an insert, an update, a delete. That the log shows no value of these."""
import base64
import json
import pathlib
import re
import socket
import sqlite3
import struct
import subprocess
import sys
import tempfile
import time

APKSIM, PLUGIN, APK, OUT = sys.argv[1:5]
NOTES = "content://ee.schimke.composeai.samples.inspected.notes/notes"
failed = 0


def check(what, right, got=""):
    global failed
    failed += not right
    print(("ok   " if right else "FAIL ") + what + ("" if right else f": {str(got)[:1500]}"), flush=True)


def b64(value):
    return base64.b64encode(json.dumps(value).encode()).decode()


def field(number, wire, body):
    return bytes([number << 3 | wire]) + (bytes([len(body)]) + body if wire == 2 else body)


def store(entries):
    return b"".join(field(1, 2, field(1, 2, key.encode()) + field(2, 2, value)) for key, value in entries.items())


def main():
    log = pathlib.Path(OUT) / "runtime.log"
    tmp = pathlib.Path(tempfile.mkdtemp(prefix="app-data-"))
    with sqlite3.connect(tmp / "shop.db") as db:
        db.executescript("""CREATE TABLE item (id INTEGER PRIMARY KEY, name TEXT NOT NULL DEFAULT 'x', price REAL, pic BLOB);
            INSERT INTO item VALUES (1, 'tea  pot', 2.5, X'0001'), (2, 'cup', NULL, NULL); CREATE VIEW cheap AS SELECT * FROM item WHERE price < 3;
            PRAGMA user_version = 7;""")
    db.close()
    seeds = {
        "databases/shop.db": (tmp / "shop.db").read_bytes(),
        "databases/broken.db": b"this is no database at all" * 8,
        "shared_prefs/settings.xml": b"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map><boolean name=\"dark\" value=\"true\" /><int name=\"opened\" value=\"3\" /></map>",
        "files/datastore/user.preferences_pb": store({"on": field(1, 0, b"\1"), "f": field(2, 5, struct.pack("<f", 0.1)), "n": field(3, 0, b"\7"),
            "s": field(5, 2, "é".encode()), "set": field(6, 2, field(1, 2, b"b") + field(1, 2, b"a")), "d": field(7, 1, struct.pack("<d", 2.5))}),
        "files/datastore/odd.preferences_pb": b"\x0b\xff\xff",
    }
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    options = [x for path, body in seeds.items() for x in ("--data-file", f"{path}={base64.b64encode(body).decode()}")]
    app = subprocess.Popen([APKSIM, "--headless", "--fresh", "--data-slots", "appdata", "--plugin", PLUGIN, "--control", str(port), *options, APK],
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
            sys.exit(f"app-data-check: the app never answered: {log.read_text()[-2000:]}")
        control.settimeout(30)
        lines = control.makefile("rw", encoding="utf-8", newline="\n")
        waited = 0

        def tell(command):
            lines.write(f"checked {command}\n")
            lines.flush()
            how, _, answer = lines.readline().rstrip("\n").partition(" ")
            return how == "ok", answer

        def send(command):
            nonlocal waited
            right, answer = tell(f"plugin app-data {command}")
            while later := re.fullmatch(r'\{"later":(\d+)}', answer):
                waited += 1
                time.sleep(0.03)
                right, answer = tell(f"plugin app-data later {later[1]}")
            return right, answer

        def said(command):
            right, answer = send(command)
            if not right:
                raise AssertionError(f"{command}: {answer}")
            return json.loads(answer)

        def refused(command, why):
            right, answer = send(command)
            check(f"refused: {command[:50]}", not right and why in answer, answer)

        tell("settle")
        tell("open inspected://fault?data=1")
        waited = 0
        held = said("db live.db SELECT * FROM held")
        check("db: what a WAL database had before the transaction the app is in", held["rows"] == [] and held["live"] is True, held)
        done = said("db live.db write INSERT INTO held VALUES (2)")
        check("db: a change waits for the app's transaction, and the app goes on", waited > 5 and done["changes"] == 1, (waited, done))
        check("db: both are there", said("db live.db SELECT n FROM held")["rows"] == [[1], [2]])
        refused("later 99", "unfinished")
        refused("later x", "unfinished")
        refused("what", "usage")

        said_all = {d["name"]: d for d in said("db")["databases"]}
        shop = said_all.get("shop.db", {})
        check("db: the files, and what the app has open", {n: d["open"] for n, d in said_all.items()}
              == {":memory:": True, "live.db": True, "shop.db": False, "broken.db": False, "starts.db": False}, said_all)
        check("db: one in memory", [t["name"] for t in said_all[":memory:"]["tables"] if t["name"] == "only"] == ["only"], said_all[":memory:"])
        check("db: version and tables", (shop.get("version"), shop.get("open"), [t["name"] for t in shop.get("tables", [])]) == (7, False, ["cheap", "item"]), shop)
        columns = {c["name"]: c for t in shop["tables"] if t["name"] == "item" for c in t["columns"]}
        check("db: columns", columns["id"].get("primaryKey") == 1 and columns["name"] == {"name": "name", "type": "TEXT", "notNull": True, "default": "'x'"}, columns)
        check("db: one that is none says so", "error" in said_all["broken.db"], said_all["broken.db"])
        rows = said("db shop.db SELECT * FROM item ORDER BY id")
        check("db: rows", rows["columns"] == ["id", "name", "price", "pic"] and rows["rows"] == [[1, "tea  pot", 2.5, {"base64": "AAE="}], [2, "cup", None, None]], rows)
        args = base64.b64encode(json.dumps([1, "cup"]).encode()).decode()
        sql = base64.b64encode(b"SELECT id,\n 'a  b' FROM item WHERE id > ? AND name = ?").decode()
        check("db: arguments, and SQL whose spaces count", said(f"db databases/shop.db args={args} sql={sql}")["rows"] == [[2, "a  b"]])
        more = said("db shop.db limit=1 SELECT id FROM item")
        check("db: a limit", more["rows"] == [[1]] and more.get("truncated") is True, more)
        for sql in ("UPDATE item SET price = 1", "PRAGMA user_version = 8", "PRAGMA user_version(8)", "PRAGMA wal_checkpoint", "WITH x AS (SELECT 1) DELETE FROM item", "WITH x AS (SELECT '--') DELETE FROM item",
                    "EXPLAIN PRAGMA query_only=1", "/* SELECT */ DROP TABLE item", "SELECT 1; DROP TABLE item"):
            right, answer = send(f"db shop.db {sql}")
            check(f"refused, or only its first part run: {sql}", not right or "DROP" in sql and "rows" in answer, answer)
        check("db: nothing changed by those", said("db shop.db SELECT count(*), sum(price) FROM item")["rows"] == [[2, 2.5]] and said("db shop.db PRAGMA user_version")["rows"] == [[7]])
        done = said("db shop.db write INSERT INTO item (name) VALUES ('new')")
        check("db: an insert", (done["changes"], done["lastInsertRowId"]) == (1, 3), done)
        check("db: an update", said("db shop.db write UPDATE item SET price = 9 WHERE id > 1")["changes"] == 2)
        said("db shop.db write CREATE INDEX by_name ON item (name)")
        refused("db none.db SELECT 1", "there are")
        refused("db shop.db SELECT nothing FROM item", "while compiling")
        refused("db shop.db write", "usage")
        live = "live.db"
        refused(f"db {live} write BEGIN", "transaction of its own")
        refused(f"db {live} write ;BEGIN", "transaction of its own")
        check("db: an open one, changed through the app", said(f"db {live} write UPDATE held SET n = 1 WHERE 0")["changes"] == 0)
        data = pathlib.Path(re.search(r"data=(\S+)", tell("stats")[1])[1])
        said("db shop.db write PRAGMA journal_mode = WAL")
        said("db shop.db write UPDATE item SET price = 3 WHERE id = 3")
        check("db: a file in WAL mode stays in it", (data / "databases/shop.db").read_bytes()[18] == 2)
        (data / "databases/shop.db-wal").touch()
        refused("db shop.db write DELETE FROM item", "SQLite of its own")
        (data / "databases/shop.db-wal").unlink()

        check("prefs: all", said("prefs").get("settings") == {"dark": {"type": "boolean", "value": True}, "opened": {"type": "int", "value": 3}}, said("prefs"))
        for command in ("set settings a%20key string two%20words 100%", "set settings l long 9007199254740993", "set settings f float 0.1",
                        'set settings tags set ["b","a"]', "remove settings dark", "set fresh new boolean true"):
            right, answer = send("prefs " + command)
            check(f"prefs {command}", right, answer)
        got = said("prefs get settings")
        check("prefs: as set", {k: v["value"] for k, v in got.items()} == {"opened": 3, "a key": "two words 100%", "l": 9007199254740993, "f": 0.1, "tags": ["a", "b"]}, got)
        check("prefs: in the file", "two words 100%" in pathlib.Path(data, "shared_prefs/settings.xml").read_text() and pathlib.Path(data, "shared_prefs/fresh.xml").exists())
        heard = said("prefs get heard")
        check("prefs: the app's listener hears of each, on the main thread", {k: v["value"] for k, v in heard.items()} == {k: True for k in ("a key", "l", "f", "tags", "dark")}, heard)
        check("prefs: clear", send("prefs clear settings")[0] and said("prefs get settings") == {})
        refused("prefs set settings n int many", "is no int")
        refused("prefs get nothing", "there are")
        refused("prefs set settings n", "usage")
        refused("prefs set a/b k string v", "no /")

        user = said("datastore user")
        check("datastore: each type", {k: (v["type"], v["value"]) for k, v in user.items()} == {"on": ("boolean", True), "f": ("float", 0.1), "n": ("int", 7),
              "s": ("string", "é"), "set": ("set", ["a", "b"]), "d": ("double", 2.5)}, user)
        both = said("datastore")
        check("datastore: one that is none says so, and the other is there", "error" in both.get("odd", {}) and both.get("user") == user, both)
        refused("datastore none", "there are")

        got = said(f"content query {NOTES}")
        check("content query: rows by type", got == {"count": 1, "columns": ["_id", "text", "weight"], "rows": [[1, "first note", 0.5]]}, got)
        got = said(f"content insert {NOTES} values={b64({'text': 'two  words'})}")
        check("content insert: the new row's URI", got == {"uri": NOTES + "/2"}, got)
        got = said(f"content update {NOTES}/1 where=_id%20=%20? args={b64(['1'])} values={b64({'text': 'changed'})}")
        check("content update: how many", got == {"updated": 1}, got)
        got = said(f"content query {NOTES} columns=_id:text sort=_id%20DESC limit=1")
        check("content query: a limit", got.get("rows") == [[2, "two  words"]] and got.get("truncated") is True and got.get("count") == 2, got)
        got = said(f"content query {NOTES} columns=text")
        check("content: as changed", got["rows"] == [["changed"], ["two  words"]], got)
        got = said(f"content delete {NOTES}/1")
        check("content delete: how many", got == {"deleted": 1}, got)
        for command, why in ((f"content query {NOTES} values={b64({})}", "usage"), (f"content insert {NOTES}", "usage"), (f"content update {NOTES}/1 values=%%", "usage"),
                             ("content", "usage"), ("content query content://nobody.at.all/x", "no provider"),
                             (f"content insert content://nobody.at.all/x values={b64({'a': 1})}", "no provider"), ("content delete content://nobody.at.all/x", "no provider"),
                             ("content query file:///etc/hostname", "no provider"), (f"content drop {NOTES}", "usage"),
                             (f"content update {NOTES}/x values={b64({'text': 'a'})}", "error: content: ")):
            right, answer = send(command)
            check(f"refused: {command[:60]}", not right and why in answer, answer)

        tell("quit")
        app.wait(20)
    finally:
        if app.poll() is None:
            app.kill()
    text = log.read_text()
    check("the log has neither a statement nor a value", "plugin app-data (" in text and not any(x in text for x in ("two%20words", "INSERT INTO", "shop.db", "_id%20")),
          [x for x in text.splitlines() if "control" in x][:9])
    print(f"app-data-check: {failed} failed" if failed else "app-data-check: ok")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
