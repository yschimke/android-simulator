"""Host (Linux x86_64) builds of a React Native app's native modules' own libraries.

    modules.py <app> <work>

Run after spike.sh, which leaves React Native's libraries in <work>/lib and <work>/build/prefab.
<app>'s release (or debug) build for x86_64 left one CMake configuration per native module under
its .cxx/ (metadata_generation_command.txt): the module's sources and the -D arguments its Gradle
build passes. Each is configured again for the host: the Android toolchain's arguments dropped,
shim/host.cmake included after project(), and its prefab packages (React Native's and other
modules') pointed at the host builds in <work>/lib. Modules are built in dependency order (a module
whose prefab names another module's library waits for it), and every library lands in <work>/lib.
"""

import glob
import os
import re
import shutil
import subprocess
import sys

here = os.path.dirname(os.path.abspath(__file__))
app, work = (os.path.abspath(a) for a in sys.argv[1:3])
only = set(sys.argv[3:])
lib = f"{work}/lib"
build = f"{work}/build/modules"

DROP = {
    "CMAKE_SYSTEM_NAME",
    "CMAKE_SYSTEM_VERSION",
    "ANDROID_PLATFORM",
    "ANDROID_ABI",
    "CMAKE_ANDROID_ARCH_ABI",
    "ANDROID_NDK",
    "CMAKE_ANDROID_NDK",
    "CMAKE_TOOLCHAIN_FILE",
    "CMAKE_MAKE_PROGRAM",
    "CMAKE_LIBRARY_OUTPUT_DIRECTORY",
    "CMAKE_RUNTIME_OUTPUT_DIRECTORY",
    "CMAKE_FIND_ROOT_PATH",
    "CMAKE_BUILD_TYPE",
    "ANDROID_STL",
    "ANDROID_TOOLCHAIN",
    "CMAKE_EXPORT_COMPILE_COMMANDS",
    "ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES",
}


def configurations():
    found = {}
    for path in glob.glob(f"{app}/**/.cxx/*/*/x86_64/metadata_generation_command.txt", recursive=True):
        if "/android/app/.cxx/" in path:
            continue  # libappmodules: spike.sh builds it
        args = [line.strip() for line in open(path) if line.strip().startswith("-")]
        source = next(a[2:] for a in args if a.startswith("-H"))
        prefab = next((a.split("=", 1)[1] for a in args if a.startswith("-DCMAKE_FIND_ROOT_PATH=")), None)
        defines = [a for a in args if a.startswith("-D") and a[2:].split("=", 1)[0] not in DROP]
        name = os.path.basename(os.path.dirname(os.path.realpath(source)))
        found[name] = (source, prefab, defines)
    return found


def prefab_packages(prefab):
    """The prefab packages' cmake/ dir, copied, with every imported library pointed at <work>/lib."""
    cmake = f"{prefab}/lib/x86_64-linux-android/cmake"
    return cmake if os.path.isdir(cmake) else None


def needs(cmake):
    """The libraries a module's prefab packages import."""
    names = set()
    for config in glob.glob(f"{cmake}/*/*Config.cmake"):
        names.update(re.findall(r'"[^"]*/lib([^/"]+)\.so"', open(config).read()))
    return names


def repoint(cmake, dest):
    shutil.rmtree(dest, ignore_errors=True)
    shutil.copytree(cmake, dest)
    for config in glob.glob(f"{dest}/*/*Config.cmake"):
        text = open(config).read()
        text = re.sub(r'"[^"]*/(lib[^/"]+\.so)"', lambda m: f'"{lib}/{m.group(1)}"', text)
        open(config, "w").write(text)


def outputs(build_dir):
    return [
        p for p in glob.glob(f"{build_dir}/**/*.so", recursive=True) if not os.path.islink(p)
    ]


configs = configurations()
print("modules:", ", ".join(sorted(configs)), file=sys.stderr)
pending = dict(configs) if not only else {k: v for k, v in configs.items() if k in only}
env = dict(os.environ, CC="clang", CXX=f"{work}/bin/clang++")
while pending:
    have = {f[3:-3] for f in os.listdir(lib) if f.endswith(".so")}
    ready = [
        n
        for n, (_, prefab, _) in pending.items()
        if not prefab or not prefab_packages(prefab) or needs(prefab_packages(prefab)) <= have
    ]
    if not ready:
        for n, (_, prefab, _) in pending.items():
            print(f"{n} waits for {sorted(needs(prefab_packages(prefab)) - have)}", file=sys.stderr)
        sys.exit("unresolvable module dependencies")
    for name in sorted(ready):
        source, prefab, defines = pending.pop(name)
        out = f"{build}/{name}"
        cmd = [
            "cmake", "-S", source, "-B", out, "-G", "Ninja",
            "-DCMAKE_BUILD_TYPE=Release",
            "-DCMAKE_CXX_FLAGS=-stdlib=libc++",
            "-DCMAKE_SHARED_LINKER_FLAGS=-stdlib=libc++",
            f"-DCMAKE_PROJECT_INCLUDE={here}/shim/host.cmake",
            f"-DCMAKE_LIBRARY_OUTPUT_DIRECTORY={out}/out",
        ] + defines
        cmake = prefab_packages(prefab) if prefab else None
        if cmake:
            repoint(cmake, f"{out}/prefab")
            cmd.append(f"-DCMAKE_PREFIX_PATH={out}/prefab")
        print(f"== {name}", file=sys.stderr, flush=True)
        subprocess.run(cmd, check=True, env=env)
        subprocess.run(["ninja", "-C", out], check=True, env=env)
        for so in outputs(f"{out}/out"):
            shutil.copy(so, lib)
            print(f"   {os.path.basename(so)}", file=sys.stderr)
