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
import json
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
        name = module_name(source)
        if name in found and found[name][0] != source:
            sys.exit(f"two CMake projects for {name}: {found[name][0]} and {source}")
        found[name] = (source, prefab, defines)
    return found


def module_name(source):
    """The npm package [source] (a CMake source dir) belongs to, `/` as `__` for a scoped one: unique
    across modules, where the directory's own name (`jni`, `cpp`, `main`) is not."""
    path = os.path.realpath(source)
    while path != os.path.dirname(path):
        manifest = os.path.join(path, "package.json")
        if os.path.isfile(manifest):
            with open(manifest) as f:
                name = json.load(f).get("name")
            if name:
                return name.lstrip("@").replace("/", "__")
        path = os.path.dirname(path)
    return os.path.relpath(os.path.realpath(source), os.path.realpath(app)).replace("/", "__")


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


def ndk_libraries():
    """liblog, libandroid and libjnigraphics as static archives of the shims, for modules that
    find_library() them (the NDK's sysroot has them) rather than linking the target by name."""
    out = f"{build}/ndk"
    os.makedirs(out, exist_ok=True)
    java = os.environ["JAVA_HOME"]
    objects = []
    for source in ("androidshim.cpp", "bitmapshim.cpp"):
        obj = f"{out}/{source}.o"
        subprocess.run(
            [env["CXX"], "-c", "-fPIC", "-O2", "-std=c++17", "-stdlib=libc++",
             f"-I{here}/shim/jni", f"-I{here}/shim/include", f"-I{java}/include", f"-I{java}/include/linux",
             f"{here}/shim/{source}", "-o", obj],
            check=True,
        )
        objects.append(obj)
    for name in ("log", "android", "jnigraphics"):
        archive = f"{out}/lib{name}.a"
        if os.path.exists(archive):
            os.remove(archive)
        subprocess.run(["ar", "rcs", archive] + objects, check=True)
    return out


# Compiler flags a module needs on the host beyond its own: name -> flags.
EXTRA_CXX_FLAGS = {
    # Its cpp/MMKVTypes.hpp includes <MMKVCore/MMKV.h> off Android (deps/mmkv/include).
    "react-native-mmkv": f"-I{here}/deps/mmkv/include",
}


def flags(name, defines):
    """The module's -D arguments, with libc++ (and any EXTRA_CXX_FLAGS) in its C++ flags."""
    result, cxx = [], ""
    for d in defines:
        key, _, value = d[2:].partition("=")
        if key in ("CMAKE_CXX_FLAGS", "CMAKE_C_FLAGS"):
            value = value.strip("'\"")
        if key == "CMAKE_CXX_FLAGS":
            cxx = value
            continue
        result.append(d)
    cxx = " ".join(f for f in (cxx, "-stdlib=libc++", EXTRA_CXX_FLAGS.get(name, "")) if f)
    return [f"-DCMAKE_CXX_FLAGS={cxx}"] + result


def build_mmkv(config):
    """libmmkv: Tencent MMKV's core at the version the prefab's headers name."""
    include = re.search(r'INTERFACE_INCLUDE_DIRECTORIES "([^"]+)"', open(config).read()).group(1)
    predef = open(f"{include}/MMKV/MMKVPredef.h").read()
    version = re.search(r'MMKV_VERSION = "(v[\d.]+)"', predef).group(1)
    source = f"{work}/src/mmkv-{version}"
    if not os.path.isdir(source):
        subprocess.run(
            ["git", "-c", "advice.detachedHead=false", "clone", "-q", "--depth", "1", "--branch",
             version, "https://github.com/Tencent/MMKV.git", source],
            check=True,
        )
    out = f"{build}/mmkv-{version}"
    subprocess.run(
        ["cmake", "-S", f"{here}/deps/mmkv", "-B", out, "-G", "Ninja", f"-DMMKV_DIR={source}",
         "-DCMAKE_BUILD_TYPE=Release", "-DCMAKE_CXX_FLAGS=-stdlib=libc++",
         "-DCMAKE_SHARED_LINKER_FLAGS=-stdlib=libc++ -fuse-ld=lld"],
        check=True, env=env,
    )
    subprocess.run(["ninja", "-C", out, "mmkv"], check=True, env=env)
    shutil.copy(f"{out}/libmmkv.so", lib)
    print(f"== mmkv {version} (a prefab dependency)\n   libmmkv.so", file=sys.stderr)


# Libraries a module's prefab packages import from a Maven AAR rather than another module, each
# built from its own sources: name -> builder(the package's Config.cmake).
DEPENDENCIES = {"mmkv": build_mmkv}


env = dict(os.environ, CC="clang", CXX=f"{work}/bin/clang++")
ndk = ndk_libraries()
configs = configurations()
print("modules:", ", ".join(sorted(configs)), file=sys.stderr)
pending = dict(configs) if not only else {k: v for k, v in configs.items() if k in only}
while pending:
    have = {f[3:-3] for f in os.listdir(lib) if f.endswith(".so")}
    ready = [
        n
        for n, (_, prefab, _) in pending.items()
        if not prefab or not prefab_packages(prefab) or needs(prefab_packages(prefab)) <= have
    ]
    if not ready:
        built = False
        for n, (_, prefab, _) in pending.items():
            cmake = prefab_packages(prefab)
            for missing in sorted(needs(cmake) - have):
                configs_of = glob.glob(f"{cmake}/*/*Config.cmake")
                config = next(
                    (c for c in configs_of if f"/lib{missing}.so" in open(c).read()), None
                )
                if missing in DEPENDENCIES and config:
                    DEPENDENCIES[missing](config)
                    have.add(missing)
                    built = True
        if built:
            continue
        for n, (_, prefab, _) in pending.items():
            print(f"{n} waits for {sorted(needs(prefab_packages(prefab)) - have)}", file=sys.stderr)
        sys.exit("unresolvable module dependencies")
    for name in sorted(ready):
        source, prefab, defines = pending.pop(name)
        out = f"{build}/{name}"
        cmd = [
            "cmake", "-S", source, "-B", out, "-G", "Ninja",
            "-DCMAKE_BUILD_TYPE=Release",
            "-DCMAKE_SHARED_LINKER_FLAGS=-stdlib=libc++ -fuse-ld=lld",  # the NDK links with lld
            f"-DCMAKE_PROJECT_INCLUDE={here}/shim/host.cmake",
            f"-DCMAKE_LIBRARY_OUTPUT_DIRECTORY={out}/out",
            f"-DCMAKE_LIBRARY_PATH={ndk}",
        ] + flags(name, defines)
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
