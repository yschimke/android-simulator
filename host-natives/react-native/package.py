"""Packages a React Native app's host libraries (spike.sh and modules.py, in <work>/lib) for release
and for host-natives/index.json.

    package.py <work> --apk <apk>... --react-native <version> --app <applicationId>
               --app-version <versionName> --app-version-code <versionCode> --out <dist>

Two archives, so what is shared is kept once and what is the app's own is kept per app version:

- host-natives-react-native-<rn>-linux-x86_64.tar.gz: React Native's own libraries (fbjni, Hermes,
  jsi, libreactnative, hermestooling, Fresco's imagepipeline), the same for every app on that
  React Native version, and the LLVM C++ runtime (libc++, libc++abi, libunwind) they all need.
- host-natives-react-native-<app>-<versionName>-<versionCode>-linux-x86_64.tar.gz: the app's own: its native
  modules' libraries, libappmodules and its codegen libraries, compiled from its sources.

Each library's RUNPATH becomes $ORIGIN (its archive's directory); a library in the other archive is
found by name once loaded, and SoLoaderHost loads a library's dependencies first.

<dist>/react-native-index.json lists, for `index.py add-react-native`, every library: its archive,
release tag, the build version it is recorded under, and the GNU build IDs of the APKs' own copies
(every ABI the given APKs carry; a universal APK carries them all). The CLI serves a React Native
library only to an APK whose copy has one of those IDs (`buildIdOnly`), so every APK ever packaged
keeps exactly its own host builds.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from index import elf_build_id  # noqa: E402

CORE = {"fbjni", "hermesvm", "jsi", "reactnative", "hermestooling", "imagepipeline"}
RUNTIME_DIR = Path("/usr/lib/llvm-18/lib")
RUNTIME = ["libc++.so.1", "libc++abi.so.1", "libunwind.so.1"]
PLATFORM = "linux-x86_64"


def apk_build_ids(apks: list[Path]) -> dict[str, set[str]]:
    """Load name -> GNU build IDs of the APKs' copies, every ABI."""
    ids: dict[str, set[str]] = {}
    for apk in apks:
        with zipfile.ZipFile(apk) as z:
            for name in z.namelist():
                m = re.fullmatch(r"lib/[^/]+/lib(.+)\.so", name)
                if m:
                    build_id = elf_build_id(z.read(name))
                    if build_id:
                        ids.setdefault(m.group(1), set()).add(build_id)
    return ids


def tarball(path: Path, files: list[Path]) -> str:
    """A reproducible .tar.gz of [files] at its root; its sha256."""
    with open(path, "wb") as raw:
        import gzip

        with gzip.GzipFile(fileobj=raw, mode="wb", mtime=0) as gz:
            with tarfile.open(fileobj=gz, mode="w", format=tarfile.PAX_FORMAT) as tar:
                for f in sorted(files, key=lambda p: p.name):
                    info = tar.gettarinfo(str(f), arcname=f.name)
                    info.uid = info.gid = 0
                    info.uname = info.gname = ""
                    info.mtime = 0
                    with open(f, "rb") as data:
                        tar.addfile(info, data)
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("work", type=Path)
    p.add_argument("--apk", type=Path, action="append", required=True)
    p.add_argument("--react-native", required=True)
    p.add_argument("--app", required=True)
    p.add_argument("--app-version", required=True)
    p.add_argument("--app-version-code", required=True, type=int)
    p.add_argument("--out", type=Path, required=True)
    a = p.parse_args()

    lib = a.work / "lib"
    stage = a.out / "stage"
    shutil.rmtree(stage, ignore_errors=True)
    a.out.mkdir(parents=True, exist_ok=True)
    ids = apk_build_ids(a.apk)

    built = {f.name[3:-3]: f for f in lib.glob("lib*.so")}
    missing = sorted(set(ids) - set(built) - {"c++_shared"})
    if missing:
        print(f"no host build of {', '.join(missing)} (the APK's)", file=sys.stderr)

    # The versionName may hold anything (`1.0.0-beta.1`, `2.0 (beta)`): only [\w.-] goes in a
    # tag or file name. The versionCode, numeric and unique per release, is what keeps them apart
    # (two builds can share a versionName, or two names sanitize alike) and is the index's build
    # version: each APK's own archive, never an earlier one's.
    rn = a.react_native
    app = f"{a.app}-{re.sub(r'[^\w.-]', '_', a.app_version)}-{a.app_version_code}"
    archives = {
        "core": (f"host-natives-react-native-{rn}", f"host-natives-react-native-{rn}-{PLATFORM}.tar.gz"),
        "app": (f"host-natives-react-native-{app}", f"host-natives-react-native-{app}-{PLATFORM}.tar.gz"),
    }
    staged: dict[str, list[Path]] = {"core": [], "app": []}
    for name, f in sorted(built.items()):
        kind = "core" if name in CORE else "app"
        dest = stage / kind / f.name
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy(f, dest)
        subprocess.run(["patchelf", "--set-rpath", "$ORIGIN", str(dest)], check=True)
        staged[kind].append(dest)
    for runtime in RUNTIME:
        dest = stage / "core" / runtime
        shutil.copy((RUNTIME_DIR / runtime).resolve(), dest)
        subprocess.run(["patchelf", "--set-rpath", "$ORIGIN", str(dest)], check=True)
        staged["core"].append(dest)

    sha = {kind: tarball(a.out / archives[kind][1], files) for kind, files in staged.items()}
    libraries = []
    for name in sorted(built):
        kind = "core" if name in CORE else "app"
        tag, archive = archives[kind]
        libraries.append(
            {
                "library": name,
                "version": rn if kind == "core" else f"{rn}-{a.app}.{a.app_version_code}",
                "tag": tag,
                "archive": archive,
                "sha256": sha[kind],
                "entry": f"lib{name}.so",
                "files": RUNTIME if kind == "core" else [],
                "androidBuildIds": sorted(ids.get(name, [])),
            }
        )
    fragment = {
        "reactNative": rn,
        "app": a.app,
        "appVersion": a.app_version,
        "appVersionCode": a.app_version_code,
        "platform": PLATFORM,
        "libraries": libraries,
    }
    (a.out / "react-native-index.json").write_text(json.dumps(fragment, indent=2) + "\n")
    shutil.rmtree(stage)
    for kind, (tag, archive) in archives.items():
        size = os.path.getsize(a.out / archive) / 1e6
        print(f"{tag}: {archive} ({size:.1f} MB)")


if __name__ == "__main__":
    main()
