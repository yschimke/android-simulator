#!/usr/bin/env python3
"""Generates SimulatorShadowGLES20 and SimulatorShadowGLES30: Java's OpenGL ES on the host's.

Every native method of android.opengl.GLES20 and GLES30 (from an SDK platform's android.jar) gets a
Robolectric @Implementation that, on a thread with a host OpenGL ES context current (HostGl), calls
LWJGL's binding of the same function, and otherwise answers with no GPU (NoGpuGles, or nothing).

Android's bindings take a pointer as an array and an offset, or a java.nio.Buffer; LWJGL's
address-taking entry points (nglXxx) take it as a long. GlMemory turns one into the other. An int
where LWJGL takes a long is a size (GLsizeiptr) or a buffer-object offset, and widens as is.
Methods with strings, a returned buffer or no LWJGL counterpart go to HostGles, written by hand.

Usage (from the repository root, with the SDK platform and LWJGL version the build uses):

  python3 simulator/core/gl/generate_gles_shadows.py \\
    --android-jar $ANDROID_HOME/platforms/android-36/android.jar \\
    --lwjgl-opengles ~/.gradle/caches/.../lwjgl-opengles-<version>.jar

It only reads class signatures (javap); it runs neither jar.
"""

import argparse
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SOURCES = os.path.join(HERE, "..", "src", "main", "java", "ee", "schimke", "composeai", "simulator")
SHADOWS = os.path.join(SOURCES, "shadows")
NO_GPU = os.path.join(SOURCES, "gl", "NoGpuGles.java")
HOST_GLES = os.path.join(SOURCES, "gl", "HostGles.java")

PRIMITIVES = {"int", "long", "float", "boolean", "byte", "short", "double", "char"}
BUFFERS = {
    "java.nio.Buffer",
    "java.nio.ByteBuffer",
    "java.nio.ShortBuffer",
    "java.nio.CharBuffer",
    "java.nio.IntBuffer",
    "java.nio.FloatBuffer",
    "java.nio.LongBuffer",
    "java.nio.DoubleBuffer",
}
# Functions that keep the pointer they are given past the call: a client-side vertex array.
RETAINED = {"glVertexAttribPointer", "glVertexAttribIPointer"}

# Natives, and the two pointer functions that check the buffer in Java first.
METHOD = re.compile(r"public static (?:native )?(\S+) (gl\w+)\(([^)]*)\);")
LWJGL_METHOD = re.compile(r"public static (?:native )?(\S+) (\w+)\(([^)]*)\);")


def javap(jar, cls):
    out = subprocess.run(
        ["javap", "-cp", jar, cls], check=True, capture_output=True, text=True
    ).stdout
    return out.splitlines()


def params(text):
    return [p.strip() for p in text.split(",")] if text.strip() else []


def android_methods(jar, cls):
    methods = []
    for line in javap(jar, cls):
        m = METHOD.search(line)
        if m:
            methods.append((m.group(1), m.group(2), params(m.group(3))))
    return methods


def lwjgl_methods(jar, cls):
    methods = {}
    for line in javap(jar, cls):
        m = LWJGL_METHOD.search(line)
        if m:
            methods.setdefault(m.group(2), []).append((m.group(1), params(m.group(3))))
    return methods


def simple(t):
    return t.replace("java.lang.", "").replace("java.nio.", "")


def java_signatures(path):
    """`name(type, type)` of each public static method in a hand-written source file."""
    text = open(path).read()
    found = set()
    for m in re.finditer(r"public static \S+ (\w+)\(([^)]*)\)", text):
        types = [" ".join(p.split()[:-1]) for p in params(m.group(2))]
        found.add((m.group(1), tuple(types)))
    return found


def collapse(types):
    """Android's parameters as C arguments: ('prim', type) | ('array', type) | ('buffer', type) | ('string', type)."""
    args = []
    i = 0
    while i < len(types):
        t = types[i]
        if t.endswith("[]") and t[:-2] in PRIMITIVES:
            if i + 1 >= len(types) or types[i + 1] != "int":
                return None
            args.append(("array", t, i))
            i += 2
            continue
        if t in BUFFERS:
            args.append(("buffer", t, i))
        elif t in PRIMITIVES:
            args.append(("prim", t, i))
        else:
            return None
        i += 1
    return args


def default_return(ret):
    if ret == "void":
        return None
    if ret == "boolean":
        return "false"
    if ret in PRIMITIVES:
        return "0"
    return "null"


def generate(android_jar, lwjgl_jar, version, lwjgl_class, parent_methods):
    methods = android_methods(android_jar, f"android.opengl.GLES{version}")
    lwjgl = {}
    for owner in ["GLES20", lwjgl_class]:
        for n, overloads in lwjgl_methods(lwjgl_jar, f"org.lwjgl.opengles.{owner}").items():
            lwjgl.setdefault(n, []).extend((owner, r, t) for r, t in overloads)
    no_gpu = java_signatures(NO_GPU)
    hand = java_signatures(HOST_GLES) if os.path.exists(HOST_GLES) else set()
    body = []
    needs_hand = []
    for ret, name, types in methods:
        if (name, tuple(types)) in parent_methods:
            continue
        names = [f"p{i}" for i in range(len(types))]
        decl = ", ".join(f"{simple(t)} {n}" for t, n in zip(types, names))
        call_args = ", ".join(names)
        key = (name, tuple(simple(t) for t in types))
        ret_s = simple(ret)
        ret_kw = "" if ret == "void" else "return "
        lines = ["  @Implementation", f"  protected static {ret_s} {name}({decl}) {{"]
        args = collapse(types)
        target = None
        if args is not None and ret in PRIMITIVES | {"void"}:
            pointers = [a for a in args if a[0] != "prim"]
            candidates = [("n" + name, c) for c in reversed(lwjgl.get("n" + name, []))]
            if not pointers:
                candidates = [(name, c) for c in reversed(lwjgl.get(name, []))] + candidates
            for c_name, (owner, c_ret, c_types) in candidates:
                if len(c_types) != len(args) or c_ret != ret:
                    continue
                ok = True
                for (kind, t, _), ct in zip(args, c_types):
                    if kind == "prim":
                        if not (t == ct or (t == "int" and ct == "long")):
                            ok = False
                    elif ct != "long":
                        ok = False
                if ok:
                    target = f"{owner}.{c_name}"
                    break
        if target is None:
            needs_hand.append(key)
            lines.append(f"    {ret_kw}HostGles.{name}({call_args});")
            lines.append("  }")
            body.append("\n".join(lines))
            continue
        fallback = (
            f"NoGpuGles.{name}({call_args})" if key in no_gpu else default_return(ret)
        )
        lines.append("    if (!HostGl.isCurrent()) {")
        if ret == "void":
            if key in no_gpu:
                lines.append(f"      {fallback};")
            lines.append("      return;")
        else:
            lines.append(f"      return {fallback};")
        lines.append("    }")
        pointers = [a for a in args if a[0] != "prim"]
        call = []
        temps = any(a[0] in ("array", "buffer") and not (name in RETAINED and a[0] == "buffer") for a in args)
        for kind, t, i in args:
            if kind == "prim":
                call.append(names[i])
            elif kind == "array":
                call.append(f"memory.array({names[i]}, {names[i + 1]})")
            elif name in RETAINED:
                call.append(f"GlMemory.retained({names[i]})")
            else:
                call.append(f"memory.buffer({names[i]})")
        invoke = f"{target}({', '.join(call)})"
        if temps:
            lines.append("    try (GlMemory memory = GlMemory.open()) {")
            lines.append(f"      {ret_kw}{invoke};")
            lines.append("    }")
        else:
            lines.append(f"    {ret_kw}{invoke};")
        lines.append("  }")
        body.append("\n".join(lines))
    missing = [k for k in needs_hand if (k[0], k[1]) not in hand]
    return body, missing, {(n, tuple(t)) for _, n, t in methods}


HEADER = """// Generated by simulator/core/gl/generate_gles_shadows.py from android.jar's
// android.opengl.GLES{version} and LWJGL's org.lwjgl.opengles.{lwjgl_class}. Do not edit; run it again.
package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.gl.GlMemory;
import ee.schimke.composeai.simulator.gl.HostGl;
import ee.schimke.composeai.simulator.gl.HostGles;
import ee.schimke.composeai.simulator.gl.NoGpuGles;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import org.lwjgl.opengles.GLES20;
import org.lwjgl.opengles.GLES30;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Java's {{@code GLES{version}}} on the host's OpenGL ES: on a thread with a host context current
 * ({{@link HostGl}}, made by {{@code EGL10}}), each call goes to the host's OpenGL ES through LWJGL,
 * with arrays and buffers passed as Android's own bindings pass them ({{@link GlMemory}}).
 * Elsewhere (no host EGL, an OpenGL ES 1 context, no context) it answers with no GPU ({{@link
 * NoGpuGles}}): setup succeeds and drawing does nothing.
 *
 * <p>Added to the shadow map by {{@code SimulatorSandbox}}{extra}.
 */
@SuppressWarnings({{"unused", "RedundantSuppression"}})
@Implements(android.opengl.GLES{version}.class)
public class SimulatorShadowGLES{version}{extends} {{
"""


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--android-jar", required=True)
    parser.add_argument("--lwjgl-opengles", required=True)
    parser.add_argument("--check", action="store_true", help="fail if the sources differ")
    a = parser.parse_args()
    seen = set()
    stale = []
    for version, lwjgl_class, extends, extra in [
        ("20", "GLES20", "", ", in place of Robolectric's"),
        ("30", "GLES30", "", ""),
    ]:
        body, missing, declared = generate(a.android_jar, a.lwjgl_opengles, version, lwjgl_class, seen)
        seen |= declared
        if missing:
            sys.stderr.write(
                "Write these in HostGles (no LWJGL counterpart, strings or a returned buffer):\n"
            )
            for name, types in missing:
                sys.stderr.write(f"  {name}({', '.join(types)})\n")
        text = (
            HEADER.format(version=version, lwjgl_class=lwjgl_class, extends=extends, extra=extra)
            + "\n"
            + "\n\n".join(body)
            + "\n}\n"
        )
        path = os.path.join(SHADOWS, f"SimulatorShadowGLES{version}.java")
        if a.check:
            if not os.path.exists(path) or open(path).read() != text:
                stale.append(path)
        else:
            with open(path, "w") as f:
                f.write(text)
    if stale:
        sys.stderr.write("Out of date: " + ", ".join(stale) + "\n")
        sys.exit(1)


if __name__ == "__main__":
    main()
