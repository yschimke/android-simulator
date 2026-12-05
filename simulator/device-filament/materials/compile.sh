#!/usr/bin/env bash
# Compiles the 3D device view's materials (*.mat here) into the .filamat files the renderer loads
# from its resources, with matc from the Filament release filament-jni is built from
# (host-natives/filament/recipe.properties): a material only loads into the engine version that
# compiled it, so run this again whenever that recipe's version changes. Linux x86_64 or macOS.
#
# OpenGL ES's shaders only (`-a opengl -p mobile`): filament-jni runs Filament's OpenGL backend
# headless on EGL, which is OpenGL ES on Linux and ANGLE's on macOS.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
recipe="$here/../../../host-natives/filament/recipe.properties"
version="$(sed -n 's/^version=//p' "$recipe")"
out="$here/../src/main/resources/ee/schimke/composeai/simulator/filament"
case "$(uname -s)" in
  Linux) asset="filament-v$version-linux.tgz" ;;
  Darwin) asset="filament-v$version-mac.tgz" ;;
  *) echo "compile.sh: no Filament release for $(uname -s)" >&2; exit 1 ;;
esac

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
curl -fsSL "https://github.com/google/filament/releases/download/v$version/$asset" -o "$work/filament.tgz"
tar -xzf "$work/filament.tgz" -C "$work" filament/bin/matc
mkdir -p "$out"
for mat in "$here"/*.mat; do
  name="$(basename "$mat" .mat)"
  "$work/filament/bin/matc" -a opengl -p mobile -o "$out/$name.filamat" "$mat"
  echo "$out/$name.filamat"
done
