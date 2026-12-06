#!/usr/bin/env python3
"""The control channel's schema is the source; this renders what follows from it.

docs/schema/android-simulator-control.schema.json describes each command's arguments
($defs/commands). From it come:

  - the command table in docs/SIMULATOR.md, between its `control-protocol` markers;
  - clients/python/android_simulator/commands.py, a method per command.

    python3 scripts/control_protocol.py           # rewrite both
    python3 scripts/control_protocol.py --check   # fail when either is out of date

To change a command's documentation or arguments, edit the schema and run this. Standard library
only.
"""

from __future__ import annotations

import argparse
import json
import keyword
import os
import re
import sys
import textwrap

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCHEMA = os.path.join(ROOT, "docs", "schema", "android-simulator-control.schema.json")
DOCS = os.path.join(ROOT, "docs", "SIMULATOR.md")
PYTHON = os.path.join(ROOT, "clients", "python", "android_simulator", "commands.py")

BEGIN = "<!-- control-protocol: generated from docs/schema/android-simulator-control.schema.json by scripts/control_protocol.py; edit the schema -->"
END = "<!-- control-protocol: end -->"

# A generated method's own parameters, which an argument of the same name gives way to.
RESERVED = {"self", "device", "timeout", "check", "args"}


def load(path: str = SCHEMA) -> dict:
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def commands(schema: dict) -> dict:
    return schema["$defs"]["commands"]


def properties(schema: dict, name: str) -> dict:
    """[name]'s arguments, a selector's keys included when it takes one."""
    command = commands(schema)[name]
    out = {}
    ref = command.get("$ref")
    if ref:
        out.update(_resolve(schema, ref).get("properties", {}))
    out.update(command.get("properties", {}))
    return out


def _resolve(schema: dict, ref: str) -> dict:
    node = schema
    for part in ref.lstrip("#/").split("/"):
        node = node[part]
    return node


# -- docs table ------------------------------------------------------------------------------------


def table(schema: dict) -> list[str]:
    """The command table's lines: one row per command, or per row a command shares or splits."""
    rows = ["| Command | Arguments | Does |", "| --- | --- | --- |"]
    shared: dict[str, list[str]] = {}
    for name, command in commands(schema).items():
        if "x-docs-row" in command:
            shared.setdefault(command["x-docs-row"], []).append(name)
    for name, command in commands(schema).items():
        if "x-docs-row" in command:
            continue
        if "x-docs-rows" in command:
            for row in command["x-docs-rows"]:
                rows.append(f"| {row['command']} |{_cell(row['arguments'])}|{_cell(row['does'])}|")
            continue
        label = " / ".join(f"`{n}`" for n in [name] + shared.get(name, []))
        arguments = command.get("x-arguments", "")
        rows.append(f"| {label} |{_cell(arguments)}|{_cell(command['description'])}|")
    return rows


def _cell(markdown: str) -> str:
    return f" {markdown} " if markdown else " "


def docs(schema: dict, text: str) -> str:
    """[text] (docs/SIMULATOR.md) with its generated table replaced."""
    start = text.index(BEGIN) + len(BEGIN)
    end = text.index(END)
    return text[:start] + "\n" + "\n".join(table(schema)) + "\n" + text[end:]


# -- Python client ---------------------------------------------------------------------------------


def snake(name: str) -> str:
    return re.sub(r"(?<=[a-z0-9])([A-Z])", r"_\1", name).lower()


def parameter(name: str) -> str:
    python = snake(name)
    if keyword.iskeyword(python) or python in RESERVED:
        python += "_"
    return python


def plain(markdown: str) -> str:
    """Markdown as a docstring reads it: links as their text, `|` unescaped."""
    text = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", markdown)
    return text.replace("\\|", "|")


def python(schema: dict) -> str:
    out = [
        '"""Every control-channel command as a method: generated from',
        "docs/schema/android-simulator-control.schema.json by scripts/control_protocol.py. Do not edit.",
        "",
        "    sim.commands.node_at(x=10, y=20)",
        '    sim.commands.screenshot(path="shot.png", display=1, device="watch")',
        "",
        "Each method sends its arguments that are not None, and any others given as keywords, and",
        "returns the reply's result. An argument named like a Python keyword or one of the method's own",
        'parameters takes a trailing underscore (`from_`, `device_`)."""',
        "",
        "from __future__ import annotations",
        "",
        "from typing import Any",
        "",
        "",
        "class Commands:",
        '    """The commands of [sim], a `Simulator`."""',
        "",
        "    def __init__(self, sim: Any) -> None:",
        "        self._sim = sim",
        "",
        "    def _send(",
        "        self, cmd: str, given: dict, device: str | None, timeout: float, check: bool, args: dict",
        "    ) -> Any:",
        "        sent = {k: v for k, v in given.items() if v is not None}",
        "        sent.update(args)",
        "        if device:",
        '            sent["device"] = device',
        "        return self._sim.cmd(cmd, timeout=timeout, check=check, **sent)",
    ]
    for name, command in commands(schema).items():
        props = properties(schema, name)
        required = command.get("required", [])
        params = ["self", "*"]
        for arg in required:
            params.append(f"{parameter(arg)}: Any")
        for arg in props:
            if arg not in required:
                params.append(f"{parameter(arg)}: Any = None")
        params += [
            "device: str | None = None",
            "timeout: float = 120",
            "check: bool = True",
            "**args: Any",
        ]
        given = ", ".join(f'"{arg}": {parameter(arg)}' for arg in props)
        lead = command.get("x-docs-row")
        description = commands(schema)[lead]["description"] if lead else command.get("description")
        if description is None:
            description = " ".join(row["does"] for row in command.get("x-docs-rows", []))
        doc = textwrap.wrap(
            f"`{name}`: {plain(description)}",
            width=92,
            break_long_words=False,
            break_on_hyphens=False,
        )
        for arg, spec in props.items():
            note = spec.get("description")
            if "enum" in spec:
                note = " / ".join(spec["enum"])
            if "default" in spec:
                note = f"{note}, " if note else ""
                note += f"default {json.dumps(spec['default'])}"
            if note:
                doc += textwrap.wrap(
                    f"{parameter(arg)}: {plain(note)}",
                    width=92,
                    initial_indent="  ",
                    subsequent_indent="    ",
                    break_long_words=False,
                    break_on_hyphens=False,
                )
        doc = [line.replace("\\", "\\\\").replace('"""', '\\"""') for line in doc]
        out += ["", f"    def {parameter(name)}("]
        out += [f"        {p}," for p in params]
        out += ["    ) -> Any:"]
        out += ['        """' + doc[0]] + [f"        {line}" for line in doc[1:]] + ['        """']
        call = f'        return self._send("{name}", {{{given}}}, device, timeout, check, args)'
        if len(call) > 100:
            call = "\n".join(
                [f"        return self._send(", f'            "{name}",', "            {"]
                + [f'                "{arg}": {parameter(arg)},' for arg in props]
                + ["            },", "            device,", "            timeout,", "            check,"]
                + ["            args,", "        )"]
            )
        out.append(call)
    return "\n".join(out) + "\n"


# --------------------------------------------------------------------------------------------------


def outputs(schema: dict) -> dict[str, str]:
    with open(DOCS, encoding="utf-8") as f:
        current = f.read()
    return {DOCS: docs(schema, current), PYTHON: python(schema)}


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--check", action="store_true", help="fail when a generated file is stale")
    options = parser.parse_args(argv)
    stale = []
    for path, text in outputs(load()).items():
        try:
            with open(path, encoding="utf-8") as f:
                current = f.read()
        except FileNotFoundError:
            current = None
        if current == text:
            continue
        if options.check:
            stale.append(os.path.relpath(path, ROOT))
        else:
            with open(path, "w", encoding="utf-8") as f:
                f.write(text)
            print("wrote", os.path.relpath(path, ROOT))
    if stale:
        print("out of date (run scripts/control_protocol.py):", ", ".join(stale), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
