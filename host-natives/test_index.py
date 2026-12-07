#!/usr/bin/env python3
"""Tests for host-natives/index.py, hermetic: Maven and downloads are faked."""

from __future__ import annotations

import copy
import hashlib
import io
import struct
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

import index


def jar(*names: str) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        for n in names:
            z.writestr(n, "x")
    return buf.getvalue()


def tarball(files: dict[str, str]) -> bytes:
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        for name, text in files.items():
            data = text.encode()
            info = tarfile.TarInfo(f"./{name}")
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
    return buf.getvalue()


class TheCheckedInIndex(unittest.TestCase):
    def test_is_valid(self):
        self.assertEqual(index.validate(index.load()), [])


class Validate(unittest.TestCase):
    def test_reports_bad_entries(self):
        bad = {
            "schema": index.SCHEMA,
            "libraries": [
                {
                    "library": "x",
                    "artifact": "a:b",
                    "builds": [
                        {
                            "version": "1.0.0",
                            "platforms": {"beos": {"url": "http://x", "sha256": "no", "entry": ""}},
                        }
                    ],
                }
            ],
        }
        errors = index.validate(bad)
        self.assertEqual(len(errors), 4, errors)

    def test_keeps_intel_mac_rows_published_before_they_were_dropped(self):
        entry = {"url": "https://x/a.jar", "sha256": "a" * 64, "entry": "lib.dylib"}
        idx = {
            "schema": index.SCHEMA,
            "libraries": [
                {
                    "library": "x",
                    "artifact": "a:b",
                    "builds": [{"version": "1.0.0", "platforms": {"macos-x86_64": entry}}],
                }
            ],
        }
        self.assertEqual(index.validate(idx), [])
        self.assertNotIn("macos-x86_64", index.PLATFORMS)


class Retries(unittest.TestCase):
    """A rate-limited public host is retried, not taken for a missing archive."""

    def _urlopen(self, statuses):
        calls = []

        def urlopen(request, timeout):
            status = statuses[len(calls)]
            calls.append(request.full_url)
            if status == 200:
                return "body"
            headers = {"Retry-After": "3"} if status == 429 else {}
            raise index.urllib.error.HTTPError(request.full_url, status, "x", headers, None)

        return urlopen, calls

    def test_retries_429_and_5xx_with_backoff_then_succeeds(self):
        urlopen, calls = self._urlopen([429, 503, 200])
        slept = []
        original = index.urllib.request.urlopen
        index.urllib.request.urlopen = urlopen
        try:
            self.assertEqual("body", index._open_public("https://h/a.jar", {}, 5, sleep=slept.append))
        finally:
            index.urllib.request.urlopen = original
        self.assertEqual(3, len(calls))
        self.assertEqual([3, 4], slept)  # Retry-After, then 2 ** 2

    def test_a_404_or_running_out_of_retries_fails(self):
        for statuses, expected in (([404], 404), ([429] * 5, 429)):
            urlopen, calls = self._urlopen(statuses)
            original = index.urllib.request.urlopen
            index.urllib.request.urlopen = urlopen
            try:
                with self.assertRaises(index.urllib.error.HTTPError) as raised:
                    index._open_public("https://h/a.jar", {}, 5, sleep=lambda _: None)
            finally:
                index.urllib.request.urlopen = original
            self.assertEqual(expected, raised.exception.code)
            self.assertEqual(len(statuses), len(calls))


class Versions(unittest.TestCase):
    def test_orders_prereleases_before_their_release(self):
        ordered = sorted(["2.7.1", "2.8.0-alpha03", "2.10.0", "2.8.0"], key=index.version_key)
        self.assertEqual(ordered, ["2.7.1", "2.8.0-alpha03", "2.8.0", "2.10.0"])


class Watch(unittest.TestCase):
    def test_adds_new_stable_versions_with_their_hash(self):
        idx = {
            "schema": index.SCHEMA,
            "libraries": [
                {
                    "library": "sqliteJni",
                    "artifact": "androidx.sqlite:sqlite-bundled",
                    "upstream": {
                        "repository": "https://maven.example",
                        "artifact": "androidx.sqlite:sqlite-bundled-jvm",
                        "since": "2.5.0",
                        "entries": {
                            "linux-x86_64": "natives/linux_x64/libsqliteJni.so",
                            # Intel Macs are not supported: watch adds no build for them.
                            "macos-x86_64": "natives/osx_x64/libsqliteJni.dylib",
                        },
                    },
                    "builds": [{"version": "2.5.0", "platforms": {}}],
                }
            ],
        }
        data = jar("natives/linux_x64/libsqliteJni.so", "natives/osx_x64/libsqliteJni.dylib")
        added = index.watch(
            idx,
            fetch_versions=lambda repo, art: ["2.4.0", "2.5.0", "2.6.0-alpha01", "2.6.0"],
            fetch_bytes=lambda url: data,
        )
        self.assertEqual(added, ["sqliteJni 2.6.0 (linux-x86_64)"])
        build = idx["libraries"][0]["builds"][-1]
        self.assertEqual(
            build["platforms"]["linux-x86_64"],
            {
                "url": "https://maven.example/androidx/sqlite/sqlite-bundled-jvm/2.6.0/"
                "sqlite-bundled-jvm-2.6.0.jar",
                "sha256": hashlib.sha256(data).hexdigest(),
                "entry": "natives/linux_x64/libsqliteJni.so",
            },
        )


class AddRelease(unittest.TestCase):
    def test_records_apple_silicon_from_an_arm64_tarball(self):
        idx = copy.deepcopy(index.load())
        for library in idx["libraries"]:
            if library.get("release", {}).get("recipe") == "graphics-path":
                library["builds"] = []
        with tempfile.TemporaryDirectory() as tmp:
            dist = Path(tmp)
            props = (
                "recipe=graphics-path\ntag=host-natives-graphics-path-1.0.1\n"
                "platform=macos-arm64\nlibrary=androidx.graphics.path\n"
                "artifact=androidx.graphics:graphics-path\nversion=1.0.1\n"
                "file=libandroidx.graphics.path.dylib\n"
            )
            data = tarball(
                {"host-natives.properties": props, "libandroidx.graphics.path.dylib": "x"}
            )
            (dist / "host-natives-graphics-path-1.0.1-macos-arm64.tar.gz").write_bytes(data)
            added = index.add_release(idx, dist)
        self.assertEqual(
            added, ["androidx.graphics.path 1.0.1 macos-arm64 from host-natives-graphics-path-1.0.1"]
        )
        library = next(l for l in idx["libraries"] if l["library"] == "androidx.graphics.path")
        self.assertEqual(set(library["builds"][0]["platforms"]), {"macos-arm64"})
        self.assertEqual(index.validate(idx), [])

    def test_records_only_apple_silicon_from_a_universal_tarball(self):
        idx = copy.deepcopy(index.load())
        # Independent of what the checked-in index already lists for graphics-path.
        for library in idx["libraries"]:
            if library.get("release", {}).get("recipe") == "graphics-path":
                library["builds"] = []
        with tempfile.TemporaryDirectory() as tmp:
            dist = Path(tmp)
            props = (
                "recipe=graphics-path\ntag=host-natives-graphics-path-1.0.1\n"
                "platform=macos-universal\nlibrary=androidx.graphics.path\n"
                "artifact=androidx.graphics:graphics-path\nversion=1.0.1\n"
                "file=libandroidx.graphics.path.dylib\n"
            )
            data = tarball(
                {"host-natives.properties": props, "libandroidx.graphics.path.dylib": "x"}
            )
            (dist / "host-natives-graphics-path-1.0.1-macos-universal.tar.gz").write_bytes(data)
            added = index.add_release(idx, dist)
        self.assertEqual(len(added), 1, added)
        library = next(l for l in idx["libraries"] if l["library"] == "androidx.graphics.path")
        build = library["builds"][0]
        self.assertEqual(build["version"], "1.0.1")
        # Intel Macs are not supported: the x86_64 slice is not indexed.
        self.assertEqual(set(build["platforms"]), {"macos-arm64"})
        self.assertEqual(
            build["platforms"]["macos-arm64"]["url"],
            "https://github.com/yschimke/android-simulator/releases/download/"
            "host-natives-graphics-path-1.0.1/host-natives-graphics-path-1.0.1-macos-universal.tar.gz",
        )
        self.assertEqual(index.validate(idx), [])
        self.assertIn("libandroidx.graphics.path.dylib", index.archive_names(data, "x.tar.gz"))


    def test_records_the_files_a_library_needs_beside_it(self):
        idx = copy.deepcopy(index.load())
        for library in idx["libraries"]:
            if library.get("release", {}).get("recipe") == "filament":
                library["builds"] = []
        with tempfile.TemporaryDirectory() as tmp:
            dist = Path(tmp)
            props = (
                "recipe=filament\ntag=host-natives-filament-1.77.3-r3\n"
                "platform=macos-arm64\nlibrary=filament-jni\n"
                "artifact=com.google.android.filament:filament-android\nversion=1.77.3\n"
                "file=libfilament-jni.dylib\nextra=libEGL.dylib libGLESv2.dylib\n"
            )
            data = tarball(
                {
                    "host-natives.properties": props,
                    "libfilament-jni.dylib": "x",
                    "libEGL.dylib": "x",
                    "libGLESv2.dylib": "x",
                }
            )
            (dist / "host-natives-filament-1.77.3-macos-arm64.tar.gz").write_bytes(data)
            index.add_release(idx, dist)
        library = next(l for l in idx["libraries"] if l["library"] == "filament-jni")
        entry = library["builds"][0]["platforms"]["macos-arm64"]
        self.assertEqual(entry["entry"], "libfilament-jni.dylib")
        self.assertEqual(entry["files"], ["libEGL.dylib", "libGLESv2.dylib"])
        self.assertEqual(index.validate(idx), [])

    def test_files_only_come_out_of_a_tarball(self):
        idx = {
            "schema": index.SCHEMA,
            "libraries": [
                {
                    "library": "x",
                    "artifact": "a:b",
                    "builds": [
                        {
                            "version": "1.0.0",
                            "platforms": {
                                "linux-x86_64": {
                                    "url": "https://example.com/x.jar",
                                    "sha256": "0" * 64,
                                    "entry": "libx.so",
                                    "files": ["liby.so"],
                                }
                            },
                        }
                    ],
                }
            ],
        }
        self.assertEqual(len(index.validate(idx)), 1, index.validate(idx))

def class_file(name: str, methods: list[tuple[int, str, str]]) -> bytes:
    """A minimal class file: [name] with [methods] as (access flags, name, descriptor)."""
    pool = [b""]

    def utf8(text: str) -> int:
        raw = text.encode()
        pool.append(b"\x01" + struct.pack(">H", len(raw)) + raw)
        return len(pool) - 1

    this = utf8(name)
    pool.append(b"\x07" + struct.pack(">H", this))
    this_class = len(pool) - 1
    body = struct.pack(">HHH", 0x21, this_class, 0) + struct.pack(">HH", 0, 0)
    body += struct.pack(">H", len(methods))
    for flags, method, descriptor in methods:
        body += struct.pack(">HHHH", flags, utf8(method), utf8(descriptor), 0)
    header = b"\xca\xfe\xba\xbe" + struct.pack(">HHH", 0, 52, len(pool))
    return header + b"".join(pool[1:]) + body + struct.pack(">H", 0)


def aar(classes: dict[str, bytes], natives: tuple[str, ...] = ()) -> bytes:
    inner = io.BytesIO()
    with zipfile.ZipFile(inner, "w") as z:
        for name, data in classes.items():
            z.writestr(name, data)
    outer = io.BytesIO()
    with zipfile.ZipFile(outer, "w") as z:
        z.writestr("classes.jar", inner.getvalue())
        for n in natives:
            z.writestr(n, "elf")
    return outer.getvalue()


class AddReactNative(unittest.TestCase):
    def fragment(self, app, version, reactnative_id, appmodules_id):
        def item(name, kind, build_id):
            core = kind == "core"
            tag = "host-natives-react-native-0.86.0" if core else f"host-natives-react-native-{app}-{version}"
            return {
                "library": name,
                "version": "0.86.0" if core else f"0.86.0-{app}.{version}",
                "tag": tag,
                "archive": f"{tag}-linux-x86_64.tar.gz",
                "sha256": ("a" if core else "b") * 64,
                "entry": f"lib{name}.so",
                "files": ["libc++.so.1"] if core else [],
                "androidBuildIds": [build_id] if build_id else [],
            }

        return {
            "reactNative": "0.86.0",
            "app": app,
            "appVersion": version,
            "platform": "linux-x86_64",
            "libraries": [
                item("reactnative", "core", reactnative_id),
                item("appmodules", "app", appmodules_id),
                item("gifimage", "app", None),
            ],
        }

    def test_keeps_every_apps_builds_and_shares_react_natives(self):
        idx = {"schema": index.SCHEMA, "libraries": []}
        index.add_react_native(idx, self.fragment("com.example", "1.0", "aaaa1111", "bbbb2222"))
        index.add_react_native(idx, self.fragment("com.example", "1.1", "aaaa1111", "cccc3333"))
        self.assertEqual(index.validate(idx), [])
        by_name = {lib["library"]: lib for lib in idx["libraries"]}
        # No build ID, no way to match an APK to it: left out.
        self.assertEqual(set(by_name), {"react-native/reactnative", "react-native/appmodules"})
        core = by_name["react-native/reactnative"]
        self.assertTrue(core["buildIdOnly"])
        self.assertEqual(core["libraryPattern"], "reactnative()")
        self.assertEqual([b["version"] for b in core["builds"]], ["0.86.0"])
        self.assertEqual(core["builds"][0]["platforms"]["linux-x86_64"]["files"], ["libc++.so.1"])
        app = by_name["react-native/appmodules"]
        self.assertEqual(
            {b["version"]: b["androidBuildIds"] for b in app["builds"]},
            {"0.86.0-com.example.1.0": ["bbbb2222"], "0.86.0-com.example.1.1": ["cccc3333"]},
        )

    def test_a_build_id_only_library_needs_build_ids(self):
        idx = {"schema": index.SCHEMA, "libraries": []}
        index.add_react_native(idx, self.fragment("com.example", "1.0", "aaaa1111", "bbbb2222"))
        idx["libraries"][0]["builds"][0]["androidBuildIds"] = []
        self.assertTrue(any("buildIdOnly" in e for e in index.validate(idx)))


class IndexPrs(unittest.TestCase):
    def _graphics_path(self, idx):
        return next(lib for lib in idx["libraries"] if lib.get("release", {}).get("recipe") == "graphics-path")

    def test_a_pr_that_only_rehashes_indexed_archives_adds_nothing(self):
        base = index.load()
        head = copy.deepcopy(base)
        for entry in self._graphics_path(head)["builds"][0]["platforms"].values():
            entry["sha256"] = "0" * 64
        self.assertEqual(index.adds(base, base, head), [])

    def test_a_pr_with_a_new_archive_adds_it(self):
        base = index.load()
        head = copy.deepcopy(base)
        build = copy.deepcopy(self._graphics_path(head)["builds"][0])
        build["version"] = "9.9.9"
        url = "https://github.com/yschimke/android-simulator/releases/download/t/new.tar.gz"
        for entry in build["platforms"].values():
            entry["url"] = url
        self._graphics_path(head)["builds"].append(build)
        self.assertTrue(index.adds(base, base, head))
        self.assertTrue(all(url in line for line in index.adds(base, base, head)
                            if line.startswith("platform")))

    def test_a_pr_that_only_adds_build_ids_adds_them(self):
        base = index.load()
        head = copy.deepcopy(base)
        build = self._graphics_path(head)["builds"][0]
        build["androidBuildIds"] = [*build.get("androidBuildIds", []), "f" * 40]
        self.assertEqual(index.adds(base, base, head),
                         [f"buildId {index.label(self._graphics_path(head))} {build['version']} {'f' * 40}"])

    def test_what_main_changed_since_the_pr_branched_is_not_the_prs(self):
        base = index.load()
        main = copy.deepcopy(base)
        self._graphics_path(main)["release"]["note"] = "changed on main"
        head = copy.deepcopy(base)
        for entry in self._graphics_path(head)["builds"][0]["platforms"].values():
            entry["sha256"] = "0" * 64
        self.assertEqual(index.adds(main, base, head), [])
        # and a change already merged into main is not new either
        self.assertEqual(index.adds(main, base, main), [])

    def test_a_pr_that_changes_an_entrys_files_at_an_indexed_url_adds_that(self):
        base = index.load()
        head = copy.deepcopy(base)
        entry = next(iter(self._graphics_path(head)["builds"][0]["platforms"].values()))
        entry["files"] = [*entry.get("files", []), "libextra.so"]
        added = index.adds(base, base, head)
        self.assertEqual(len(added), 1)
        self.assertTrue(added[0].startswith("platform"))

    def test_a_pr_that_changes_an_entrys_library_path_adds_that(self):
        base = index.load()
        head = copy.deepcopy(base)
        entry = next(iter(self._graphics_path(head)["builds"][0]["platforms"].values()))
        entry["entry"] = "lib/" + entry["entry"]
        entry["sha256"] = "0" * 64
        self.assertEqual(len(index.adds(base, base, head)), 1)

    def test_a_release_is_found_in_any_repository(self):
        idx = index.load()
        url = next(iter(self._graphics_path(idx)["builds"][0]["platforms"].values()))["url"]
        tag = url.split("/releases/download/")[1].split("/")[0]
        self.assertEqual(index.released(idx, tag), url)
        self.assertIsNone(index.released(idx, "host-natives-graphics-path-0.0.0"))


class NativeApi(unittest.TestCase):
    def test_lists_only_native_methods(self):
        cls = class_file(
            "androidx/graphics/path/PathIteratorImpl",
            [(0x0100 | 0x0008, "internalPathIterator", "(Landroid/graphics/Path;IIIF)J"),
             (0x0001, "next", "()I")],
        )
        self.assertEqual(
            index.native_api(aar({"androidx/graphics/path/PathIteratorImpl.class": cls})),
            ["androidx.graphics.path.PathIteratorImpl.internalPathIterator"
             "(Landroid/graphics/Path;IIIF)J"],
        )


class WatchRecipes(unittest.TestCase):
    def library(self):
        return {
            "schema": index.SCHEMA,
            "libraries": [{
                "library": "androidx.graphics.path",
                "artifact": "androidx.graphics:graphics-path",
                "fixedIn": "1.1.0",
                "release": {"recipe": "graphics-path"},
                "builds": [{"version": "1.0.1", "platforms": {"linux-x86_64": {
                    "url": "https://x/a.tar.gz", "sha256": "a" * 64, "entry": "lib.so"}}}],
            }],
        }

    def test_same_api_reuses_the_build_and_a_changed_one_asks_for_a_release(self):
        v1 = aar({"A.class": class_file("A", [(0x0100, "n", "()V")])})
        v2 = aar({"A.class": class_file("A", [(0x0100, "n", "(I)V")])})
        archives = {"1.0.1": v1, "1.0.2": v1, "1.0.3": v2}
        idx = self.library()
        added, rebuild = index.watch_recipes(
            idx,
            fetch_versions=lambda repo, art: ["1.0.0", "1.0.1", "1.0.2", "1.0.3", "1.1.0"],
            fetch_bytes=lambda url: archives[url.rsplit("/", 2)[-2]],
        )
        self.assertEqual(added, ["androidx.graphics.path 1.0.2: native API unchanged, reuses 1.0.1"])
        self.assertEqual(len(rebuild), 1, rebuild)
        self.assertIn("1.0.3", rebuild[0])
        builds = idx["libraries"][0]["builds"]
        self.assertEqual(builds[-1]["sameAs"], "1.0.1")
        self.assertEqual(builds[-1]["platforms"], builds[0]["platforms"])
        self.assertEqual(index.validate(idx), [])

    def test_a_build_id_only_library_is_never_reused(self):
        idx = self.library()
        idx["libraries"][0]["buildIdOnly"] = True
        idx["libraries"][0]["builds"][0]["androidBuildIds"] = ["aaaa1111"]
        added, rebuild = index.watch_recipes(
            idx,
            fetch_versions=lambda repo, art: ["1.0.1", "1.0.2"],
            fetch_bytes=lambda url: self.fail(f"fetched {url}"),
        )
        self.assertEqual(added, [])
        self.assertEqual(len(rebuild), 1, rebuild)
        self.assertIn("1.0.2", rebuild[0])
        self.assertEqual(len(idx["libraries"][0]["builds"]), 1)


class Survey(unittest.TestCase):
    def test_reads_a_zip_listing_from_its_tail(self):
        data = jar(*(f"dir/file{i}.txt" for i in range(50)))
        tail = data[-200:]
        names = index.zip_names_from(tail, lambda a, b: data[a : b + 1])
        self.assertEqual(len(names), 50)
        self.assertEqual(names[0], "dir/file0.txt")

    def test_finds_android_natives_and_the_host_sibling(self):
        archives = {
            "sqlite-bundled-android-2.7.1.aar": ["jni/arm64-v8a/libsqliteJni.so", "classes.jar"],
            "sqlite-bundled-jvm-2.7.1.jar": ["natives/linux_x64/libsqliteJni.so"],
            "sqlite-2.7.1.aar": ["classes.jar"],
        }
        rows = index.survey_group(
            "androidx.sqlite",
            {
                "sqlite": ["2.7.1"],
                "sqlite-bundled-android": ["2.7.1", "2.8.0-alpha03"],
                "sqlite-bundled-jvm": ["2.7.1"],
                "sqlite-bundled-iosarm64": ["2.7.1"],
            },
            names=lambda url: archives.get(url.rsplit("/", 1)[-1]),
        )
        self.assertEqual(len(rows), 1)
        row = rows[0]
        self.assertEqual(row["version"], "2.7.1")
        self.assertEqual(row["libraries"], ["sqliteJni"])
        self.assertEqual(row["host"]["artifact"], "androidx.sqlite:sqlite-bundled-jvm")
        text = index.render_survey(rows, index.load())
        self.assertIn("| `androidx.sqlite:sqlite-bundled-android` | 2.7.1 | `sqliteJni` |", text)


class Cache(unittest.TestCase):
    env = {"COO_MAVEN_URL": "https://cache.example/", "COO_MAVEN_USER": "u", "COO_MAVEN_TOKEN": "t"}

    def test_routes_public_maven_hosts_only_when_fully_configured(self):
        url, headers = index.via_cache(
            "https://dl.google.com/dl/android/maven2/androidx/x/maven-metadata.xml", self.env
        )
        self.assertEqual(url, "https://cache.example/google/androidx/x/maven-metadata.xml")
        self.assertTrue(headers["Authorization"].startswith("Basic "))
        self.assertEqual(
            index.via_cache("https://repo1.maven.org/maven2/a/b.jar", self.env)[0],
            "https://cache.example/central/a/b.jar",
        )
        self.assertIsNone(index.via_cache("https://github.com/x/releases/a.tar.gz", self.env))
        self.assertIsNone(
            index.via_cache("https://repo1.maven.org/maven2/a/b.jar", {"COO_MAVEN_URL": "x"})
        )

    def test_a_server_ignoring_range_still_answers(self):
        class Whole:
            status = 200

            def __init__(self, data):
                self.data = data

            def read(self):
                return self.data

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

        data = bytes(range(100))
        with mock.patch.object(index, "_open", return_value=Whole(data)):
            self.assertEqual(index.fetch_range("https://x/a.jar", "10-19"), data[10:20])
            self.assertEqual(index.fetch_range("https://x/a.jar", "-5"), data)


def elf_with_build_id(build_id: bytes) -> bytes:
    """A minimal little-endian ELF64 whose one PT_NOTE holds an NT_GNU_BUILD_ID."""
    note = struct.pack("<III", 4, len(build_id), 3) + b"GNU\0" + build_id
    elf = bytearray(120 + len(note))
    elf[0:7] = b"\x7fELF\x02\x01\x01"
    struct.pack_into("<Q", elf, 0x20, 64)
    struct.pack_into("<HH", elf, 0x36, 56, 1)
    struct.pack_into("<IIQQQQQQ", elf, 64, 4, 0, 120, 0, 0, len(note), len(note), 4)
    elf[120:] = note
    return bytes(elf)


class BuildIds(unittest.TestCase):
    def test_reads_the_gnu_build_id(self):
        self.assertEqual(index.elf_build_id(elf_with_build_id(b"\xde\xad\xbe\xef")), "deadbeef")
        self.assertIsNone(index.elf_build_id(b"not an elf" * 10))

    def test_backfill_records_ids_once_including_none(self):
        idx = {
            "schema": index.SCHEMA,
            "libraries": [{
                "library": "conscrypt_jni",
                "artifact": "org.conscrypt:conscrypt-android",
                "android": {"repository": "https://m", "artifact": "org.conscrypt:conscrypt-android"},
                "builds": [{"version": "2.8.0", "platforms": {}},
                           {"version": "2.7.0", "platforms": {}, "androidBuildIds": []}],
            }],
        }
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w") as z:
            z.writestr("jni/arm64-v8a/libother.so", elf_with_build_id(b"\xff\xff\xff\xff"))
            z.writestr("jni/arm64-v8a/libconscrypt_jni.so", elf_with_build_id(b"\x01\x02\x03\x04"))
        archive = buffer.getvalue()
        fetched = []
        index.backfill_build_ids(idx, fetch_bytes=lambda url: fetched.append(url) or archive)
        builds = idx["libraries"][0]["builds"]
        self.assertEqual(builds[0]["androidBuildIds"], ["01020304"])
        self.assertEqual(len(fetched), 1, "2.7.0 is already recorded, as having none")

    def test_build_ids_from_one_classified_jar_per_abi(self):
        library = {
            "library": "gdx",
            "artifact": "com.badlogicgames.gdx:gdx",
            "android": {"repository": "https://m", "artifact": "com.badlogicgames.gdx:gdx-platform",
                        "classifiers": ["natives-arm64-v8a", "natives-x86_64"]},
        }
        jars = {}
        for abi, build_id in [("arm64-v8a", b"\x01\x02\x03\x04"), ("x86_64", b"\x05\x06\x07\x08")]:
            buffer = io.BytesIO()
            with zipfile.ZipFile(buffer, "w") as z:
                z.writestr(f"{abi}/libgdx.so", elf_with_build_id(build_id))
                z.writestr(f"{abi}/libgdx-freetype.so", elf_with_build_id(b"\xff\xff\xff\xff"))
            jars[f"https://m/com/badlogicgames/gdx/gdx-platform/1.14.1/"
                 f"gdx-platform-1.14.1-natives-{abi}.jar"] = buffer.getvalue()
        self.assertEqual(index.android_build_ids(library, "1.14.1", fetch_bytes=jars.__getitem__),
                         ["01020304", "05060708"])


class Patterns(unittest.TestCase):
    library = {"library": "zstd-jni", "libraryPattern": "zstd-jni-(.+)",
               "artifact": "com.github.luben:zstd-jni"}

    def test_a_pattern_matches_versioned_names(self):
        self.assertEqual(index.matches(self.library, "zstd-jni-1.5.7-9").group(1), "1.5.7-9")
        self.assertIsNone(index.matches(self.library, "zstd"))
        self.assertEqual(index.validate({"schema": index.SCHEMA, "libraries": [self.library]}), [])

    def test_watch_fills_the_version_into_entries_and_honours_stable(self):
        idx = {"schema": index.SCHEMA, "libraries": [dict(self.library, builds=[], upstream={
            "repository": "https://m", "artifact": "com.github.luben:zstd-jni",
            "since": "1.5.7-9", "stable": r"^\d+\.\d+\.\d+-\d+$",
            "entries": {"linux-x86_64": "linux/amd64/libzstd-jni-{version}.so"}})]}
        added = index.watch(
            idx,
            fetch_versions=lambda r, a: ["1.5.7-8", "1.5.7-10", "1.5.8-rc1"],
            fetch_bytes=lambda url: jar(f"linux/amd64/libzstd-jni-{url.split('/')[-2]}.so"),
        )
        self.assertEqual(added, ["zstd-jni 1.5.7-10 (linux-x86_64)"])
        self.assertEqual(
            idx["libraries"][0]["builds"][0]["platforms"]["linux-x86_64"]["entry"],
            "linux/amd64/libzstd-jni-1.5.7-10.so",
        )

    def test_watch_fetches_a_classified_jar(self):
        idx = {"schema": index.SCHEMA, "libraries": [{
            "library": "gdx", "artifact": "com.badlogicgames.gdx:gdx", "builds": [],
            "upstream": {"repository": "https://m", "artifact": "com.badlogicgames.gdx:gdx-platform",
                         "classifier": "natives-desktop", "entries": {"linux-x86_64": "libgdx64.so"}}}]}
        fetched = []
        index.watch(idx, fetch_versions=lambda r, a: ["1.14.1"],
                    fetch_bytes=lambda url: fetched.append(url) or jar("libgdx64.so"))
        self.assertEqual(fetched, ["https://m/com/badlogicgames/gdx/gdx-platform/1.14.1/"
                                   "gdx-platform-1.14.1-natives-desktop.jar"])
        self.assertEqual(idx["libraries"][0]["builds"][0]["platforms"]["linux-x86_64"]["entry"],
                         "libgdx64.so")

    def test_numeric_suffixes_sort_after_their_release(self):
        self.assertEqual(
            sorted(["1.5.7-10", "1.5.7", "1.5.7-9", "1.5.7-rc1"], key=index.version_key),
            ["1.5.7-rc1", "1.5.7", "1.5.7-9", "1.5.7-10"],
        )


if __name__ == "__main__":
    unittest.main()
