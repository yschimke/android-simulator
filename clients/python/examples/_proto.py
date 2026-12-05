"""Helpers the prototypes share: what a screen is, what can be tapped on it, and writing a scenario
or an HTML contact sheet. Standard library only, as the client is."""

from __future__ import annotations

import hashlib
import html
import json
import os
import sys
from typing import Any, Iterable

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))

from android_simulator import Simulator, SimulatorError  # noqa: E402

__all__ = [
    "Simulator",
    "SimulatorError",
    "clickables",
    "label_of",
    "screen_key",
    "write_contact_sheet",
    "write_scenario",
]


def label_of(node: dict) -> str | None:
    """The label a scenario's `tap` and the client's `tap()` find a node by: its text, else its
    content description."""
    return node.get("text") or node.get("desc") or None


def clickables(sim: Simulator, device: str | None = None) -> list[dict]:
    """The clickable nodes that have a label, in hierarchy order, one per label."""
    seen: set[str] = set()
    out = []
    for node in sim.nodes(device):
        label = label_of(node)
        if not label or "clickable" not in (node.get("flags") or []) or label in seen:
            continue
        seen.add(label)
        out.append(node)
    return out


def screen_key(sim: Simulator, device: str | None = None) -> str:
    """A screen's identity: its activity plus the labels shown, ignoring their order and anything
    that looks like a clock or a counter, so a ticking time does not make every look a new screen."""
    labels = sorted(
        t for t in sim.texts(device) if not any(ch.isdigit() for ch in t) or len(t) > 24
    )
    raw = json.dumps([sim.activity(device), labels])
    return hashlib.sha1(raw.encode()).hexdigest()[:12]


def write_scenario(path: str, name: str, steps: Iterable[Any], **setup: Any) -> str:
    """Writes a `--scenario` file. YAML is a superset of JSON, so each step is written as a JSON
    flow mapping and the file needs no YAML library to write or to read back."""
    lines = [f"name: {json.dumps(name)}"]
    for key, value in setup.items():
        lines.append(f"{key}: {json.dumps(value)}")
    lines.append("steps:")
    for step in steps:
        lines.append(f"  - {json.dumps(step)}")
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w") as f:
        f.write("\n".join(lines) + "\n")
    return path


def write_contact_sheet(path: str, title: str, cells: list[dict]) -> str:
    """An HTML page of screenshots. Each cell is `{"image": <path relative to the page>, "caption":
    str, "detail": str?, "bad": bool?}`."""
    items = []
    for cell in cells:
        border = "#d33" if cell.get("bad") else "#ccc"
        detail = html.escape(cell.get("detail") or "")
        items.append(
            f'<figure style="border:2px solid {border}">'
            f'<img src="{html.escape(cell["image"])}" loading="lazy">'
            f"<figcaption><b>{html.escape(cell['caption'])}</b><br><small>{detail}</small>"
            "</figcaption></figure>"
        )
    page = f"""<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>{html.escape(title)}</title>
<style>
body {{ font: 14px system-ui, sans-serif; margin: 24px; background: #fafafa; }}
main {{ display: grid; grid-template-columns: repeat(auto-fill, minmax(220px, 1fr)); gap: 16px; }}
figure {{ margin: 0; padding: 8px; background: #fff; border-radius: 8px; }}
img {{ width: 100%; border-radius: 4px; background: #000; }}
figcaption {{ margin-top: 6px; overflow-wrap: anywhere; }}
</style></head>
<body><h1>{html.escape(title)}</h1><main>{''.join(items)}</main></body></html>
"""
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w") as f:
        f.write(page)
    return path
