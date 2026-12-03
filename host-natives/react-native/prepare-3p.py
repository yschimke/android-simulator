"""Lays out React Native's third-party C++ (third-party-ndk/) as ReactAndroid's Gradle build does.

    prepare-3p.py <react-native package> <sources> <out> boost=1_83_0 glog=0.3.5

<sources> holds git clones of double-conversion, folly, fast_float, fmt and glog at the versions
React Native pins (spike.sh clones them). Boost is the host's headers (/usr/include/boost), which
must be the version React Native pins. The copies mirror ReactAndroid/build.gradle.kts's
prepare* tasks and the Gradle plugin's PrepareGlogTask and PrepareBoostTask.
"""

import glob
import os
import shutil
import sys

rn, src, out = sys.argv[1:4]
versions = dict(arg.split("=", 1) for arg in sys.argv[4:])
boost, glog = versions["boost"], versions["glog"]
jni = f"{rn}/ReactAndroid/src/main/jni/third-party"


def tree(a, b):
    shutil.copytree(a, b, dirs_exist_ok=True)


shutil.rmtree(out, ignore_errors=True)
os.makedirs(out)

# Boost: headers only, plus the context switching assembly React Native ships for each ABI.
os.makedirs(f"{out}/boost/boost_{boost}")
shutil.copy(f"{jni}/boost/CMakeLists.txt", f"{out}/boost/")
tree(f"{jni}/boost/asm", f"{out}/boost/asm")
os.symlink("/usr/include/boost", f"{out}/boost/boost_{boost}/boost")

# double-conversion: its src/ as double-conversion/.
os.makedirs(f"{out}/double-conversion/double-conversion")
shutil.copy(f"{jni}/double-conversion/CMakeLists.txt", f"{out}/double-conversion/")
for f in glob.glob(f"{src}/double-conversion/src/*"):
    shutil.copy(f, f"{out}/double-conversion/double-conversion/")

tree(f"{src}/folly/folly", f"{out}/folly/folly")
shutil.copy(f"{jni}/folly/CMakeLists.txt", f"{out}/folly/")
tree(f"{src}/fast_float/include", f"{out}/fast_float/include")
shutil.copy(f"{jni}/fast_float/CMakeLists.txt", f"{out}/fast_float/")
tree(f"{src}/fmt/include", f"{out}/fmt/include")
tree(f"{src}/fmt/src", f"{out}/fmt/src")
shutil.copy(f"{jni}/fmt/CMakeLists.txt", f"{out}/fmt/")

# glog: its sources, each *.h.in filled in and flattened into glog/, then React Native's own
# CMakeLists.txt and config.h over them (Gradle's copy order makes React Native's config.h win),
# and the public headers under exported/glog/.
tokens = {
    "ac_cv_have_unistd_h": "1",
    "ac_cv_have_stdint_h": "1",
    "ac_cv_have_systypes_h": "1",
    "ac_cv_have_inttypes_h": "1",
    "ac_cv_have_libgflags": "0",
    "ac_google_start_namespace": "namespace google {",
    "ac_cv_have_uint16_t": "1",
    "ac_cv_have_u_int16_t": "1",
    "ac_cv_have___uint16": "0",
    "ac_google_end_namespace": "}",
    "ac_cv_have___builtin_expect": "1",
    "ac_google_namespace": "google",
    "ac_cv___attribute___noinline": "__attribute__ ((noinline))",
    "ac_cv___attribute___noreturn": "__attribute__ ((noreturn))",
    "ac_cv___attribute___printf_4_5": "__attribute__((__format__ (__printf__, 4, 5)))",
}
g = f"{out}/glog"
os.makedirs(g)
for root, _, files in os.walk(f"{src}/glog/src"):
    for name in files:
        path = os.path.join(root, name)
        if name.endswith(".h.in"):
            text = open(path).read()
            for key, value in tokens.items():
                text = text.replace(f"@{key}@", value)
            with open(f"{g}/{name[:-3]}", "w") as f:
                f.write(text)
        else:
            dest = f"{g}/glog-{glog}/{os.path.relpath(path, f'{src}/glog')}"
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            shutil.copy(path, dest)
shutil.copy(f"{jni}/glog/CMakeLists.txt", g)
shutil.copy(f"{jni}/glog/config.h", g)
os.makedirs(f"{g}/exported/glog")
for name in ["stl_logging.h", "logging.h", "raw_logging.h", "vlog_is_on.h"]:
    shutil.copy(f"{g}/{name}", f"{g}/exported/glog/")
shutil.copy(f"{g}/glog-{glog}/src/glog/log_severity.h", f"{g}/exported/glog/")
