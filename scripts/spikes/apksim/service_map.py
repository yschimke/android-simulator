#!/usr/bin/env python3
"""A spike: turn apksim's `--trace-services` traces into a service-usage map, and guess how the
Robolectric simulator answers each call. See docs/design/experiments/APKSIM_SERVICE_MAP.md.

    ANDROID_CLI_APKSIM=1 android --no-metrics apksim -- app.apk --headless --timeout 20 \
        --fresh --trace-services=$PWD/app.trace
    python3 scripts/spikes/apksim/service_map.py *.trace \
        --shadows-jar <lib-robolectric>/shadows-framework-<version>.jar --repo . --out map.md

The trace is tab-separated, one line per call to one of apksim's fake system services:
`seq ms thread interface method kind args result`, where `kind` is `impl` (a hand-written answer),
`default` (an empty stub answered with a default) or `threw`.

The coverage column is a static guess, by name. It is not what the simulator did:

- `plumbing`: the process's own start-up and window traffic (`ActivityThread`, `ViewRootImpl`),
  which Robolectric drives itself instead of sending to a `system_server`;
- `stand-in`: a main source file under `simulator/` names the AIDL interface, so the simulator
  serves or hooks that binder;
- `shadow`: a shadow of a class in front of the service (Robolectric's, or the simulator's own), or
  a Robolectric class that names the interface, has a method of the binder method's name, or of
  the API it is known by (`ALIASES`);
- `delegate`: Robolectric's `ServiceManager` answers the binder from a delegate object;
- `quiet-default`: the service is in Robolectric's `ServiceManager`, or a Robolectric class names
  the interface, and no shadow was found by name. If the call reaches the binder, a proxy answers
  it with null, zero or false;
- `missing`: nothing in Robolectric or the simulator names the interface.
"""

from __future__ import annotations

import argparse
import collections
import json
import pathlib
import re
import struct
import subprocess
import sys
import zipfile

# The classes an app reaches each service through, by AIDL interface: the `ServiceManager` name,
# and the framework classes whose shadows could answer before the binder is reached. Written by
# hand for the interfaces the sample traces show; an interface that is not here gets no `shadow`
# answer. `plumbing` marks traffic Robolectric never sends.
FRONTS: dict[str, tuple[str | None, tuple[str, ...], bool]] = {
    "IServiceManager": (None, ("ServiceManager",), True),
    "IActivityClientController": (None, ("ActivityClient",), True),
    "IWindowSession": (None, ("WindowManagerGlobal", "ViewRootImpl"), True),
    "IProtoLogConfigurationService": ("protolog_configuration", (), True),
    "IActivityManager": (
        "activity",
        (
            "ActivityManager",
            "Service",
            "ActivityThread",
            "ContextImpl",
            "Instrumentation",
            "ContentResolver",
            "Application",
            "StrictMode",
        ),
        False,
    ),
    "IActivityTaskManager": ("activity_task", ("ActivityTaskManager", "Activity"), False),
    "IPackageManager": ("package", ("ApplicationPackageManager", "PackageManager"), False),
    "IDisplayManager": ("display", ("DisplayManagerGlobal", "DisplayManager", "Display"), False),
    "IWindowManager": ("window", ("WindowManagerGlobal", "WindowManagerImpl"), False),
    "IUiModeManager": ("uimode", ("UiModeManager", "UIModeManager"), False),
    "IVoiceInteractionManagerService": ("voiceinteraction", ("VoiceInteractor",), False),
    "IInputMethodManager": ("input_method", ("InputMethodManager",), False),
    "IAccessibilityManager": ("accessibility", ("AccessibilityManager",), False),
    "IInputManager": ("input", ("InputManager", "InputManagerGlobal", "InputDevice"), False),
    "INetworkManagementService": ("network_management", ("NetworkSecurityPolicy",), False),
    "INotificationManager": ("notification", ("NotificationManager",), False),
    "ITextServicesManager": ("textservices", ("TextServicesManager",), False),
    "IAudioService": ("audio", ("AudioManager",), False),
    "IContentCaptureManager": ("content_capture", ("ContentCaptureManager",), False),
    "IConnectivityManager": ("connectivity", ("ConnectivityManager", "Proxy"), False),
    "IShortcutService": ("shortcut", ("ShortcutManager",), False),
    "IAppWidgetService": ("appwidget", ("AppWidgetManager", "AppWidgetHost"), False),
    "IContentService": ("content", ("ContentResolver",), False),
    "IUserManager": ("user", ("UserManager",), False),
    "IUsbManager": ("usb", ("UsbManager",), False),
    "IJobScheduler": ("jobscheduler", ("JobScheduler", "JobSchedulerImpl"), False),
    "IStorageManager": ("mount", ("StorageManager",), False),
    "IClipboard": ("clipboard", ("ClipboardManager",), False),
    "IAutoFillManager": ("autofill", ("AutofillManager",), False),
    "IAlarmManager": ("alarm", ("AlarmManager",), False),
}

# Binder methods whose name is not the API's: the names to look for in the shadows instead.
ALIASES: dict[str, tuple[str, ...]] = {
    "enqueueNotificationWithTag": ("notify", "notifyAsUser"),
    "cancelNotificationWithTag": ("cancel", "cancelAsUser"),
    "registerReceiverWithFeature": ("registerReceiver", "registerReceiverWithContext"),
    "getIntentSenderWithFeature": ("getActivity", "getBroadcast", "getService"),
    "sendIntentSender": ("send",),
    "getInfoForIntentSender": ("getCreatorPackage", "getIntent"),
    "startActivity": ("execStartActivity",),
    "getContentProvider": ("acquireProvider", "acquireUnstableProvider"),
    "checkPermissionForDevice": ("checkPermission",),
    "stopServiceToken": ("stopSelf", "stopSelfResult"),
    "registerCallbackWithEventMask": ("registerDisplayListener", "registerCallback"),
    "relayout2": ("relayout",),
    "getAllPendingJobsInNamespace": ("getAllPendingJobs",),
}

# Start-up and component traffic on `IActivityManager`: plumbing, whatever the interface.
PLUMBING_METHODS = {
    "attachApplication",
    "finishAttachApplication",
    "publishContentProviders",
    "reportOptimizationInfo",
    "serviceDoneExecuting",
    "notifyDexLoad",
}

ORDER = ["missing", "quiet-default", "delegate", "shadow", "stand-in", "plumbing"]


def read_trace(path: pathlib.Path) -> list[dict]:
    calls = []
    for line in path.read_text(errors="replace").splitlines():
        if line.startswith("#") or not line.strip():
            continue
        parts = line.split("\t")
        if len(parts) < 6 or not parts[0].isdigit():
            continue  # the rest of an argument that held a newline
        calls.append(
            {
                "interface": parts[3],
                "method": parts[4],
                "kind": parts[5],
                "args": parts[6] if len(parts) > 6 else "",
            }
        )
    return calls


def utf8_constants(data: bytes) -> set[str]:
    """The UTF-8 constants of a class file: its method, field and class names and its strings."""
    out: set[str] = set()
    count = struct.unpack(">H", data[8:10])[0]
    at, index = 10, 1
    while index < count:
        tag = data[at]
        if tag == 1:
            size = struct.unpack(">H", data[at + 1 : at + 3])[0]
            out.add(data[at + 3 : at + 3 + size].decode("utf-8", "replace"))
            at += 3 + size
        elif tag in (5, 6):
            at += 9
            index += 1
        elif tag in (7, 8, 16, 19, 20):
            at += 3
        elif tag == 15:
            at += 4
        else:
            at += 5
        index += 1
    return out


class Robolectric:
    """What a shadows-framework jar says: the services in `ServiceManager`, and each shadow."""

    def __init__(self, jar: pathlib.Path | None):
        self.services: dict[str, str] = {}  # interface simple name -> service name
        self.names: set[str] = set()  # every service name in `ServiceManager`
        self.delegates: set[str] = set()
        self.shadows: dict[str, set[str]] = {}  # shadowed simple name -> names in the shadow
        self.naming: dict[str, dict[str, set[str]]] = {}  # interface -> class naming it -> names
        if jar is None:
            return
        listing = subprocess.run(
            ["javap", "-c", "-p", "-cp", str(jar), "org.robolectric.shadows.ShadowServiceManager"],
            capture_output=True,
            text=True,
            check=True,
        ).stdout
        name = interface = None
        for line in listing.splitlines():
            if m := re.search(r"// String (\S+)$", line):
                name = m.group(1)
                self.names.add(name)
            elif m := re.search(r"// class (\S+)$", line):
                simple = m.group(1).rsplit("/", 1)[-1]
                if simple.startswith("I") and name:
                    interface = simple
                    self.services[interface] = name
                elif "Delegate" in simple and interface:
                    self.delegates.add(interface)
        with zipfile.ZipFile(jar) as z:
            for entry in z.namelist():
                if not entry.endswith(".class"):
                    continue
                names = utf8_constants(z.read(entry))
                simple = entry.rsplit("/", 1)[-1].removesuffix(".class")
                m = re.fullmatch(r"Shadow(\w+)", simple)
                if m:
                    self.shadows.setdefault(m.group(1), set()).update(names)
                for name in names:
                    # A class constant: android/app/IActivityManager, or its $Stub.
                    n = re.fullmatch(r"(?:\w+/)+(I[A-Z]\w+?)(?:\$Stub)?", name)
                    if n:
                        self.naming.setdefault(n.group(1), {}).setdefault(
                            simple.split("$")[0], set()
                        ).update(names)


class Simulator:
    """What the repository's main sources say: its shadows, and who names an AIDL interface."""

    def __init__(self, repo: pathlib.Path | None):
        self.shadows: dict[str, list[tuple[str, str]]] = {}  # shadowed simple name -> (file, text)
        self.sources: list[tuple[str, str]] = []
        if repo is None:
            return
        for path in sorted((repo / "simulator").glob("*/src/main/**/*")):
            if path.suffix not in (".java", ".kt"):
                continue
            text = path.read_text(errors="replace")
            rel = str(path.relative_to(repo))
            self.sources.append((rel, text))
            for m in re.finditer(r"@Implements\(\s*(?:value\s*=\s*|className\s*=\s*\")?([\w.$]+)", text):
                simple = m.group(1).removesuffix(".class").replace("$", ".").rsplit(".", 1)[-1]
                self.shadows.setdefault(simple, []).append((rel, text))

    def naming(self, interface: str) -> list[str]:
        word = re.compile(rf"\b{interface}\b")
        return [rel for rel, text in self.sources if word.search(text)]


def cover(interface: str, method: str, robolectric: Robolectric, simulator: Simulator):
    """(coverage, evidence) for one binder method."""
    service, fronts, plumbing = FRONTS.get(interface, (None, (), False))
    if plumbing or method in PLUMBING_METHODS:
        return "plumbing", ""
    stand_ins = simulator.naming(interface)
    if stand_ins:
        return "stand-in", pathlib.PurePath(stand_ins[0]).name
    names = (method, *ALIASES.get(method, ()))
    call = re.compile(rf"\b(?:{'|'.join(map(re.escape, names))})\s*\(")
    for front in fronts:
        for rel, text in simulator.shadows.get(front, []):
            if call.search(text):
                return "shadow", pathlib.PurePath(rel).name
    for front in fronts:
        if any(name in robolectric.shadows.get(front, ()) for name in names):
            return "shadow", f"Shadow{front}"
    naming = robolectric.naming.get(interface, {})
    for owner, constants in sorted(naming.items()):
        if any(name in constants for name in names):
            return "shadow", owner
    if interface in robolectric.delegates:
        return "delegate", "ShadowServiceManager"
    if interface in robolectric.services:
        return "quiet-default", f'"{robolectric.services[interface]}" proxy'
    if naming:
        return "quiet-default", f"{sorted(naming)[0]} names the interface"
    return "missing", ""


def build(traces: list[pathlib.Path], robolectric: Robolectric, simulator: Simulator) -> dict:
    rows: dict[tuple[str, str], dict] = {}
    apps: dict[str, dict] = {}
    for trace in traces:
        app = trace.stem
        calls = read_trace(trace)
        kinds = collections.Counter(call["kind"] for call in calls)
        services = collections.Counter(
            call["args"].strip('()"')
            for call in calls
            if call["interface"] == "IServiceManager" and call["method"].startswith("getService")
        )
        apps[app] = {"calls": len(calls), "kinds": dict(kinds), "services": dict(services)}
        for call in calls:
            key = (call["interface"], call["method"])
            row = rows.setdefault(
                key,
                {
                    "interface": key[0],
                    "method": key[1],
                    "calls": 0,
                    "apps": {},
                    "apksim": collections.Counter(),
                    "example": call["args"][:120],
                },
            )
            row["calls"] += 1
            row["apps"][app] = row["apps"].get(app, 0) + 1
            row["apksim"][call["kind"]] += 1
    for row in rows.values():
        row["coverage"], row["evidence"] = cover(
            row["interface"], row["method"], robolectric, simulator
        )
        row["apksim"] = dict(row["apksim"])
    ranked = sorted(
        rows.values(),
        key=lambda r: (ORDER.index(r["coverage"]), -len(r["apps"]), -r["calls"], r["method"]),
    )
    lookups: dict[str, dict] = {}
    for app, info in apps.items():
        for service, count in info["services"].items():
            entry = lookups.setdefault(service, {"service": service, "apps": 0, "lookups": 0})
            entry["apps"] += 1
            entry["lookups"] += count
    interfaces = {service: interface for interface, (service, _, _) in FRONTS.items() if service}
    for entry in lookups.values():
        service = entry["service"]
        entry["robolectric"] = service in robolectric.names
        interface = interfaces.get(service)
        entry["calls"] = sum(r["calls"] for r in rows.values() if r["interface"] == interface)
        entry["apksim"] = "default" if any(
            r["interface"] == interface and r["apksim"].get("default") for r in rows.values()
        ) else ""
    services = sorted(
        lookups.values(),
        key=lambda e: (e["robolectric"], -e["apps"], e["service"]),
    )
    return {"apps": apps, "services": services, "rows": ranked}


def markdown(result: dict) -> str:
    apps, rows = result["apps"], result["rows"]
    out = ["## Apps", "", "| App | Calls | impl | default | threw | Services looked up |", "| --- | ---: | ---: | ---: | ---: | ---: |"]
    for app, info in sorted(apps.items()):
        kinds = info["kinds"]
        out.append(
            f"| {app} | {info['calls']} | {kinds.get('impl', 0)} | {kinds.get('default', 0)} |"
            f" {kinds.get('threw', 0)} | {len(info['services'])} |"
        )
    totals = collections.Counter(row["coverage"] for row in rows)
    out += ["", "## Coverage", "", "| Coverage | Methods | Calls |", "| --- | ---: | ---: |"]
    for coverage in ORDER:
        calls = sum(row["calls"] for row in rows if row["coverage"] == coverage)
        out.append(f"| {coverage} | {totals.get(coverage, 0)} | {calls} |")
    out += [
        "",
        "## Services looked up",
        "",
        "| Service | Apps | Lookups | Calls traced | In Robolectric's ServiceManager |",
        "| --- | ---: | ---: | ---: | --- |",
    ]
    for entry in result["services"]:
        out.append(
            f"| {entry['service']} | {entry['apps']} | {entry['lookups']} | {entry['calls']} |"
            f" {'yes' if entry['robolectric'] else 'no'} |"
        )
    out += [
        "",
        "## Methods",
        "",
        "| Coverage | Interface | Method | Apps | Calls | apksim | Evidence |",
        "| --- | --- | --- | ---: | ---: | --- | --- |",
    ]
    for row in rows:
        apksim = ", ".join(f"{k} {v}" for k, v in sorted(row["apksim"].items()))
        out.append(
            f"| {row['coverage']} | {row['interface']} | {row['method']} | {len(row['apps'])} |"
            f" {row['calls']} | {apksim} | {row['evidence']} |"
        )
    return "\n".join(out) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("traces", nargs="+", type=pathlib.Path)
    parser.add_argument("--shadows-jar", type=pathlib.Path, help="Robolectric's shadows-framework jar")
    parser.add_argument("--repo", type=pathlib.Path, help="this repository, for the simulator's shadows")
    parser.add_argument("--format", choices=("md", "json"), default="md")
    parser.add_argument("--out", type=pathlib.Path)
    args = parser.parse_args()
    result = build(args.traces, Robolectric(args.shadows_jar), Simulator(args.repo))
    text = markdown(result) if args.format == "md" else json.dumps(result, indent=2) + "\n"
    if args.out:
        args.out.write_text(text)
    else:
        sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
