#!/usr/bin/env bash
# Builds the host Flutter shim, libflutter.so, into <out-dir>: docs/design/SIMULATOR_FLUTTER.md.
#
#   host-natives/flutter/build.sh <out-dir>
#
# The shim registers FlutterJNI's natives and runs the app on Flutter's Linux embedder engine,
# which it loads at run time (the CLI fetches libflutter_engine.so for the APK's engine revision).
# It is built from the vendored embedder header alone, so one build serves every revision.
# `:simulator-cli:stageFlutter` runs this for the distribution's lib-flutter/.
#
# Needs a C++17 compiler (clang++ or g++; CXX) and a JDK's include/ (JAVA_HOME). Linux only.
set -euo pipefail

out=${1:?usage: build.sh <out-dir>}
here=$(cd "$(dirname "$0")" && pwd)
java_home=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac || command -v java)")")")}
cxx=${CXX:-$(command -v clang++ || command -v g++)}
mkdir -p "$out"
"$cxx" -std=c++17 -O2 -fPIC -shared -fvisibility=hidden -Wall -Wno-unused-parameter \
  -I"$here/shim/include" -I"$java_home/include" -I"$java_home/include/linux" \
  "$here/shim/flutter_shim.cc" -o "$out/libflutter.so" -ldl -lpthread
echo "$out/libflutter.so"
