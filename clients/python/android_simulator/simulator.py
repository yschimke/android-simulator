"""Drive `android-simulator --control stdio` from Python: commands, events and the UI helpers tests
need, standard library only.

    from android_simulator import Simulator

    with Simulator(["app-debug.apk"], args=["--launcher"]) as sim:
        sim.permissions(policy="grant")
        sim.tap("Settings")                    # a node's text, else its description
        sim.wait_for("Dark theme")
        sim.screenshot("out/settings.png")
        assert not sim.app_errors()

Every command takes `device=` (`"watch"`, `"phone/<package>"`) for paired and multi-app runs, and
every UI helper `display=` (default 0) for a device's other displays: a glasses app's projected
activity is on the phone's display 1 after "Show on glasses".
Events arrive on a reader thread; handlers registered with `on()` run on a thread of their own, in
order, so a handler may answer an event with a command (a peripheral answering a GATT write).
"""

from __future__ import annotations

import json
import os
import queue
import shlex
import subprocess
import tempfile
import sys
import threading
import time
from typing import TYPE_CHECKING, Any, Callable, Iterable

from .commands import Commands

if TYPE_CHECKING:
    from .browser import Browser

Event = dict
Predicate = Callable[[Event], bool]

#: `startService` / `bindService` intents to Google Play services' own internal services, which the
#: simulator provides at the API level rather than as services: every app using Play services sends
#: some at startup. Reported as `error` events, they are not the app's errors.
PLAY_SERVICES_NOISE = ("com.google.android.gms", "com.android.vending")


class SimulatorError(RuntimeError):
    """A command failed (`ok: false`), timed out, or the simulator exited."""


def default_cli() -> list[str]:
    """`$SIM_CLI` (split like a shell), else `android-simulator` on the PATH, else
    `compose-preview android-simulator`."""
    configured = os.environ.get("SIM_CLI")
    if configured:
        return shlex.split(configured)
    for path in os.environ.get("PATH", "").split(os.pathsep):
        if os.access(os.path.join(path, "android-simulator"), os.X_OK):
            return ["android-simulator"]
    return ["compose-preview", "android-simulator"]


class Simulator:
    """One simulator session: the CLI started with `--control stdio`, which has no window unless
    [window] asks for one (`--window`: a person watches the test drive the app).

    `apks` are the APKs as the CLI takes them (the first is the app on screen); `args` are further
    CLI flags (`--launcher`, `--pair`, `--app`, `--network`, …). `log` is a file for the
    simulator's stderr (the app's logcat and Robolectric's output), else it is discarded.

    `state` are device fixtures, each a `--state` file path or a dict of the same document: the
    Bluetooth, USB and other devices present at launch, the battery, network and accounts, the
    `launch` flags the setup needs and the `services` it talks to (see docs/SIMULATOR.md, "Device
    state"). They layer in order; a dict's relative `include` and `dir` resolve against the
    working directory.

    `browser` is the `--browser` mode (`device`, `script`, `host` or `none`); unset, the CLI's
    default for a driven launch, `device`, unless a fixture's `launch` says otherwise.

    With `SIM_CAPTURE_NETWORK=1` in the environment (the reusable workflow's `capture-network`),
    the session records the app's HTTP traffic from launch (`--inspect-network`) and captures its
    TCP connections to a pcapng file (`--pcap`, at `pcap_path`), which a failing test's
    `android_simulator.testing.save_failure` keeps and a passing one's `close()` deletes.
    """

    def __init__(
        self,
        apks: Iterable[str] = (),
        *,
        args: Iterable[str] = (),
        state: Iterable["str | os.PathLike[str] | dict"] = (),
        cli: list[str] | None = None,
        window: bool = False,
        browser: str | None = None,
        log: str | None = None,
        env: dict[str, str] | None = None,
        ready_timeout: float = 900,
        verbose: bool = False,
    ) -> None:
        command = [*(cli or default_cli()), *apks, "--control", "stdio"]
        if window:
            command.append("--window")
        if browser:
            command.extend(["--browser", browser])
        self._state_files: list[str] = []
        for fixture in state:
            command.extend(["--state", self._state_path(fixture)])
        command.extend(args)
        #: The `--pcap` file while the session captures (`SIM_CAPTURE_NETWORK`), else None.
        self.pcap_path: str | None = None
        if os.environ.get("SIM_CAPTURE_NETWORK", "").lower() in ("1", "true", "yes"):
            self.pcap_path = _capture_file()
            command.extend(["--inspect-network", "--pcap", self.pcap_path])
        #: The file the simulator's stderr goes to (`log`), else None.
        self.log_path: str | None = os.path.abspath(log) if log else None
        self.verbose = verbose
        self.ready_timeout = ready_timeout
        self._log = open(log, "w") if log else subprocess.DEVNULL
        self._peer = False
        self.process = subprocess.Popen(
            command,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=self._log,
            text=True,
            bufsize=1,
            env={**os.environ, **(env or {})},
        )
        self._start_threads()

    @classmethod
    def peer(cls, *, verbose: bool = False) -> "Simulator":
        """The simulator that started this process as a [peer](docs/SIMULATOR.md#peers): commands go
        out on stdout and replies and the peer's events come in on stdin, so `GattPeripheral` and
        the rest work unchanged. `print` goes to stderr from here on (the simulator logs it with
        the peer's name), as stdout is the channel. `serve()` keeps the process alive until the
        simulator ends it.

            radio = MeshCoreRadio.load(sys.argv[1])
            sim = Simulator.peer()
            radio.attach(sim)
            sim.serve()
        """
        self = cls.__new__(cls)
        self.verbose = verbose
        self.log_path = None
        self.pcap_path = None
        self.ready_timeout = 0
        self._log = subprocess.DEVNULL
        self._state_files = []
        self._peer = True
        channel = os.fdopen(os.dup(sys.stdout.fileno()), "w", buffering=1)
        sys.stdout = sys.stderr
        self.process = _StdioChannel(sys.stdin, channel)
        self._start_threads()
        return self

    def serve(self) -> None:
        """A peer's main loop: returns when the simulator closes the peer's stdin."""
        self.process.wait()

    def _start_threads(self) -> None:
        self._lock = threading.Lock()
        self._next_id = 0
        self._commands: Commands | None = None
        self._pending: dict[int, queue.Queue] = {}
        self._events: list[Event] = []
        self._cond = threading.Condition()
        self._handlers: list[tuple[Predicate, Callable[[Event], Any]]] = []
        self._dispatch: queue.Queue = queue.Queue()
        self._closers: list[Callable[[], Any]] = []
        threading.Thread(target=self._read, name="simulator-reader", daemon=True).start()
        threading.Thread(target=self._run_handlers, name="simulator-events", daemon=True).start()

    # -- lifecycle ---------------------------------------------------------------------------------

    def __enter__(self) -> "Simulator":
        self.wait_ready()
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()

    def wait_ready(self, devices: int | None = None, timeout: float | None = None) -> Event:
        """Waits for `ready` from [devices] simulators (default: as many as the args start: two with
        `--pair`); returns the last `ready` event."""
        if self._peer:
            # A peer starts once the simulator is up; there is nothing to wait for.
            return {}
        if devices is None:
            devices = 2 if "--pair" in self.process.args else 1
        deadline = time.time() + (timeout or self.ready_timeout)
        with self._cond:
            while True:
                ready = [e for e in self._events if e.get("event") == "ready"]
                if len(ready) >= devices:
                    return ready[-1]
                if self.process.poll() is not None:
                    raise SimulatorError(f"the simulator exited with {self.process.returncode}")
                left = deadline - time.time()
                if left <= 0:
                    raise SimulatorError("timed out waiting for the simulator to be ready")
                self._cond.wait(min(left, 1))

    def on_close(self, action: Callable[[], Any]) -> None:
        """Runs [action] when the session closes, after its event handlers have stopped: a device
        peer stops its worker here."""
        self._closers.append(action)

    def _run_closers(self) -> None:
        closers, self._closers = self._closers, []
        for action in closers:
            try:
                action()
            except Exception as e:  # one failing must not keep the others from stopping
                print(f"android_simulator: close hook failed: {e!r}", file=sys.stderr)

    def close(self) -> None:
        if self._peer:
            # The simulator owns a peer's lifetime; closing only stops the handlers.
            self._dispatch.put(None)
            self._run_closers()
            return
        if self.process.poll() is None:
            try:
                self.cmd("quit", timeout=10, check=False)
            except SimulatorError:
                pass
        try:
            self.process.wait(timeout=20)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()
        self._dispatch.put(None)
        self._run_closers()
        for stream in (self.process.stdin, self.process.stdout):
            try:
                stream.close()
            except (OSError, ValueError):
                pass
        if self._log is not subprocess.DEVNULL:
            self._log.close()
        for path in [*self._state_files, *([self.pcap_path] if self.pcap_path else [])]:
            try:
                os.remove(path)
            except OSError:
                pass

    def _state_path(self, fixture: "str | os.PathLike[str] | dict") -> str:
        if not isinstance(fixture, dict):
            return os.fspath(fixture)
        # Written where a relative include resolves as it would for a file in the working directory.
        fd, path = tempfile.mkstemp(prefix=".simulator-state-", suffix=".json", dir=os.getcwd())
        with os.fdopen(fd, "w") as f:
            json.dump(fixture, f)
        self._state_files.append(path)
        return path

    # -- commands ----------------------------------------------------------------------------------

    @property
    def commands(self) -> "Commands":
        """Every command as a method, generated from the control channel's schema
        (`commands.py`): `sim.commands.node_at(x=10, y=20)`."""
        if self._commands is None:
            self._commands = Commands(self)
        return self._commands

    def cmd(self, _command: str, *, timeout: float = 120, check: bool = True, **args: Any) -> Any:
        """Sends `{"cmd": _command, **args}` and returns its `result` (the whole reply when
        `check=False` and it failed). Raises `SimulatorError` on `ok: false` when `check`."""
        with self._lock:
            self._next_id += 1
            ident = self._next_id
            replies: queue.Queue = queue.Queue()
            self._pending[ident] = replies
            line = json.dumps({"id": ident, "cmd": _command, **args})
            if self.verbose:
                print("->", line[:400], file=sys.stderr)
            if self.process.poll() is not None:
                self._pending.pop(ident, None)
                raise SimulatorError(f"the simulator exited with {self.process.returncode}")
            try:
                self.process.stdin.write(line + "\n")
                self.process.stdin.flush()
            except (BrokenPipeError, ValueError):
                # It exited between the poll and the write: its stdin is closed.
                self._pending.pop(ident, None)
                raise SimulatorError("the simulator exited") from None
        try:
            reply = replies.get(timeout=timeout)
        except queue.Empty:
            raise SimulatorError(f"{_command}: no answer in {timeout}s") from None
        finally:
            self._pending.pop(ident, None)
        if reply.get("ok"):
            return reply.get("result", {})
        if check:
            raise SimulatorError(f"{_command} {args}: {reply.get('error')}")
        return reply

    # -- events ------------------------------------------------------------------------------------

    @property
    def events(self) -> list[Event]:
        """Every event so far, in order (a copy)."""
        with self._cond:
            return list(self._events)

    def mark(self) -> int:
        """A position in the event list: pass it as `since` to see only later events."""
        with self._cond:
            return len(self._events)

    def on(self, match: str | Predicate, handler: Callable[[Event], Any]) -> None:
        """Calls [handler] for each later event [match] selects (an event name, or a predicate)."""
        self._handlers.append((_predicate(match), handler))

    def wait_event(
        self, match: str | Predicate, *, timeout: float = 30, since: int = 0, **fields: Any
    ) -> Event:
        """The first event at or after [since] that [match] selects and whose [fields] equal the
        given values: `sim.wait_event("permissions", state="answered", since=m)`."""
        predicate = _predicate(match)
        deadline = time.time() + timeout
        with self._cond:
            while True:
                for event in self._events[since:]:
                    if predicate(event) and all(event.get(k) == v for k, v in fields.items()):
                        return event
                if self.process.poll() is not None:
                    raise SimulatorError(f"the simulator exited with {self.process.returncode}")
                left = deadline - time.time()
                if left <= 0:
                    raise SimulatorError(f"no {match} event {fields or ''} in {timeout}s")
                self._cond.wait(min(left, 1))

    def app_errors(self, since: int = 0) -> list[Event]:
        """The `error` events at or after [since] that are the app's: Play services' own service
        intents, which every app using it sends at startup, are left out."""
        out = []
        for event in self.events[since:]:
            if event.get("event") != "error":
                continue
            intent = event.get("intent") or {}
            target = intent.get("package") or (intent.get("component") or "").split("/")[0]
            if event.get("kind") in ("startService", "bindService") and target in PLAY_SERVICES_NOISE:
                continue
            out.append(event)
        return out

    # -- the UI ------------------------------------------------------------------------------------

    def wait_still(self, ms: int = 3000, device: str | None = None, display: int | None = None) -> Any:
        """Lets the app run until [display]'s screen stops changing (at most [ms] of simulated
        time)."""
        return self.cmd("wait", until="still", ms=ms, **_target(device, display))

    def info(self, device: str | None = None, display: int | None = None) -> dict:
        """`info`; with [display], its `width`, `height`, `density` and `activity` are that
        display's."""
        return self.cmd("info", **_target(device, display))

    def nodes(self, device: str | None = None, display: int | None = None) -> list[dict]:
        """Every node of the hierarchy, flattened: `text`, `desc`, `resourceId`, `bounds`, `flags`."""
        flat: list[dict] = []
        _walk(self.cmd("hierarchy", flat=True, **_target(device, display)), flat)
        return flat

    def texts(self, device: str | None = None, display: int | None = None) -> list[str]:
        """Each node's text or description, in hierarchy order."""
        out = []
        for node in self.nodes(device, display):
            for key in ("text", "desc"):
                if node.get(key):
                    out.append(node[key])
        return out

    def find(
        self,
        label: str | None = None,
        *,
        device: str | None = None,
        display: int | None = None,
        **selector: Any,
    ) -> list[dict]:
        """Nodes matching [label] (a node's text, else its content description, else text
        containing it) or an explicit selector (`text`, `textContains`, `desc`, `descContains`,
        `resourceId`, `cls`, `clickable`)."""
        for sel in _selectors(label, selector):
            nodes = self.cmd("find", **sel, **_target(device, display)).get("nodes") or []
            if nodes:
                return nodes
        return []

    def wait_for(
        self,
        label: str | None = None,
        *,
        timeout: float = 20,
        device: str | None = None,
        display: int | None = None,
        **selector: Any,
    ) -> list[dict]:
        """Waits until [label] (or the selector) is on screen; raises with what is shown instead."""
        deadline = time.time() + timeout
        while True:
            nodes = self.find(label, device=device, display=display, **selector)
            if nodes:
                return nodes
            if time.time() > deadline:
                shown = self.texts(device, display)[:40]
                raise SimulatorError(f"{label or selector} is not shown; the screen has {shown}")
            self.cmd("wait", ms=500, **_device(device))

    def tap(
        self,
        label: str | None = None,
        *,
        index: int | None = None,
        scroll: bool = False,
        settle: bool = True,
        device: str | None = None,
        display: int | None = None,
        **selector: Any,
    ) -> Any:
        """Taps the node [label] names (text, else description, else text containing it) or the
        selector picks. With several matches, [index] chooses (`-1` the last: a card's button after
        its title of the same text). [scroll] swipes up until it is shown."""
        where = _target(device, display)
        if label is None and "x" in selector and "y" in selector:
            reply = self.cmd("tap", x=selector["x"], y=selector["y"], **where)
        else:
            if scroll:
                self.scroll_to(label, device=device, display=display, **selector)
            for sel in _selectors(label, selector):
                nodes = self.cmd("find", **sel, **where).get("nodes") or []
                if not nodes:
                    continue
                chosen = 0 if index is None else index % len(nodes)
                reply = self.cmd("tap", index=chosen, **sel, **where)
                break
            else:
                shown = self.texts(device, display)[:40]
                raise SimulatorError(f"nothing to tap for {label or selector}; the screen has {shown}")
        if settle:
            self.wait_still(device=device, display=display)
        return reply

    def scroll_to(
        self,
        label: str | None = None,
        *,
        max_swipes: int = 8,
        device: str | None = None,
        display: int | None = None,
        **selector: Any,
    ) -> list[dict]:
        """Swipes up (scrolling content down) until [label] is shown clear of the screen's bottom
        edge: a node only peeking in there (under the gesture bar, its center within the bottom
        tenth) is nudged up by a shorter swipe, as a tap on it would miss."""
        where = _target(device, display)
        size = None
        nodes: list[dict] = []
        for _ in range(max_swipes + 1):
            nodes = self.find(label, device=device, display=display, **selector)
            if size is None:
                info = self.info(device, display)
                size = info.get("width", 540), info.get("height", 960)
            w, h = size
            if nodes and any(_clear_of_bottom(n, h) for n in nodes):
                return nodes
            if nodes:  # at the bottom edge: a short swipe, so it is not scrolled past the top
                self.cmd("swipe", x1=w // 2, y1=int(h * 0.6), x2=w // 2, y2=int(h * 0.4), **where)
            else:
                self.cmd("swipe", x1=w // 2, y1=int(h * 0.8), x2=w // 2, y2=int(h * 0.3), **where)
            self.wait_still(1500, device=device, display=display)
        if nodes:
            return nodes  # it never left the edge (the end of the content): tap it there
        raise SimulatorError(f"{label or selector} is not shown after {max_swipes} swipes")

    def type_text(
        self,
        text: str,
        device: str | None = None,
        display: int | None = None,
        *,
        replace: bool = False,
    ) -> Any:
        """Types into the focused field. [replace] empties it first (a pre-filled URL field), in
        the simulator: no Ctrl+A or Delete to send."""
        args = {"replace": True} if replace else {}
        return self.cmd("text", text=text, **args, **_target(device, display))

    def browser(self, device: str | None = None) -> "Browser":
        """The app's browser, in this run's `--browser` mode: see `android_simulator.browser`."""
        from .browser import Browser

        return Browser(self, device)

    def touchpad(
        self,
        gesture: str = "tap",
        *,
        display: int | None = None,
        settle: bool = True,
        device: str | None = None,
        **stroke: Any,
    ) -> Any:
        """A stroke on AI glasses' touchpad: `tap`, `swipe_forward`, `swipe_backward`, `swipe_up`
        or `swipe_down`, to the focused item, by default on the connected glasses' display. A
        Glimmer list moves its focus on a swipe and clicks the focused item on a tap. [stroke] may
        give `x1`, `y1`, `x2`, `y2` (or `x`, `y`) in touchpad coordinates instead of a gesture, and
        `durationMs` with either."""
        args = dict(stroke)
        if "x1" not in stroke and "x" not in stroke:
            args["gesture"] = gesture
        reply = self.cmd("touchpad", **args, **_target(device, display))
        if settle:
            # The display the stroke went to: the glasses' by default.
            self.wait_still(1500, device=device, display=reply.get("display", display))
        return reply

    def key(
        self, key: str | int, *, settle: bool = True, device: str | None = None, display: int | None = None
    ) -> Any:
        """Presses [key] (`"ENTER"`, `"DPAD_DOWN"`, a key code) on [display]'s focused window."""
        reply = self.cmd("key", key=key, **_target(device, display))
        if settle:
            self.wait_still(1500, device=device, display=display)
        return reply

    def back(self, device: str | None = None, display: int | None = None) -> Any:
        reply = self.cmd("back", **_target(device, display))
        self.wait_still(2000, device=device, display=display)
        return reply

    def screenshot(
        self, path: str, device: str | None = None, display: int | None = None, **args: Any
    ) -> Any:
        """A PNG of [display]'s screen at [path] (directories made)."""
        path = os.path.abspath(path)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        return self.cmd("screenshot", path=path, **args, **_target(device, display))

    # -- network inspector -------------------------------------------------------------------------

    def record_network(self, on: bool = True, device: str | None = None) -> Any:
        """Starts (or stops) the network inspector recording the app's OkHttp 5 traffic."""
        return self.cmd("http", record=on, **_device(device))

    def exchanges(self, limit: int = 50, device: str | None = None) -> list[dict]:
        """The newest HTTP exchanges the inspector kept, oldest first."""
        return self.cmd("http", limit=limit, **_device(device))["exchanges"]

    def exchange(self, exchange_id: int, redact: bool = True, device: str | None = None) -> dict:
        """One exchange in full: headers and bodies (credential headers redacted unless asked)."""
        return self.cmd("http", exchange=exchange_id, redact=redact, **_device(device))

    def save_netlog(self, path: str, redact: bool = True, device: str | None = None) -> str:
        """Writes the kept exchanges and their sockets as a Chrome NetLog at [path]."""
        path = os.path.abspath(path)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        return self.cmd("http", netlog=path, redact=redact, **_device(device))["netlog"]

    def start_pcap(self, path: str, device: str | None = None) -> dict:
        """Starts a Wireshark capture (pcapng) of the app's TCP connections at [path]."""
        path = os.path.abspath(path)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        return self.cmd("pcap", path=path, **_device(device))

    def stop_pcap(self, summary: bool = False, device: str | None = None) -> dict:
        """Ends the capture; with [summary], tshark's summary of it when tshark is installed."""
        return self.cmd("pcap", stop=True, summary=summary, **_device(device))

    def save_har(self, path: str, redact: bool = True, device: str | None = None) -> str:
        """Writes the kept exchanges as a HAR 1.2 file at [path] (directories made)."""
        path = os.path.abspath(path)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        return self.cmd("http", har=path, redact=redact, **_device(device))["har"]

    def replay_network(
        self,
        har: str | None,
        *,
        miss: str | None = None,
        ignore_query_params: list[str] | None = None,
        match_body: bool | None = None,
        device: str | None = None,
    ) -> Any:
        """Loads a HAR 1.2 file for OkHttp 5 replay, or stops replay when [har] is None."""
        args: dict[str, Any] = {}
        if har is None:
            args["replay"] = None
        else:
            args["replay"] = os.path.abspath(har)
        if miss is not None:
            args["replayMiss"] = miss
        if ignore_query_params is not None:
            args["ignoreQueryParams"] = list(ignore_query_params)
        if match_body is not None:
            args["matchBody"] = match_body
        return self.cmd("http", **args, **_device(device))

    def set_network_routes(self, routes: list[dict[str, Any]], device: str | None = None) -> Any:
        """Sets per-route HTTP mock/fault-injection rules (replaces existing routes)."""
        return self.cmd("http", routes=routes, **_device(device))

    def clear_network_routes(self, device: str | None = None) -> Any:
        """Clears all per-route HTTP mock/fault-injection rules."""
        return self.cmd("http", clearRoutes=True, **_device(device))

    def activity(self, device: str | None = None, display: int | None = None) -> str | None:
        """The activity on top of [display]."""
        return self.info(device, display).get("activity")

    # -- system shortcuts --------------------------------------------------------------------------

    def permissions(self, device: str | None = None, **args: Any) -> Any:
        """`permissions`: `policy="grant"`, `grant=[…]`, `deny=[…]`, `answer=…`."""
        return self.cmd("permissions", **args, **_device(device))

    def findings(
        self,
        *,
        since: int = 0,
        scan: bool = False,
        enable: str | list[str] | None = None,
        ignore: str | list[str] | None = None,
        device: str | None = None,
    ) -> dict:
        """`findings`: the runtime findings after `since` (a `seq`; pass the answer's `next`).
        `scan` judges the screen now; `enable` / `ignore` turn rules on and off (`all`, a group
        such as `a11y`, or rule ids). Off until the launch's `--findings` or an `enable` turns a
        rule on. Each finding names the rule it broke and the Android skill that fixes it."""
        args: dict[str, Any] = {"since": since}
        if scan:
            args["scan"] = True
        if enable is not None:
            args["enable"] = enable
        if ignore is not None:
            args["ignore"] = ignore
        return self.cmd("findings", **args, **_device(device))

    def privacy(
        self,
        *,
        scan: bool = True,
        canaries: bool | dict[str, Any] | None = None,
        consent_granted: bool = False,
        consent_label: str | None = None,
        clear: bool = False,
        device: str | None = None,
    ) -> dict:
        """`privacy`: canary seeding, sensitive API access log, egress hits, SDK attribution, and
        pre-consent violations."""
        args: dict[str, Any] = {}
        if scan:
            args["scan"] = True
        if canaries is not None:
            args["canaries"] = canaries
        if consent_granted:
            args["consentGranted"] = True
        if consent_label is not None:
            args["consentLabel"] = consent_label
        if clear:
            args["clear"] = True
        return self.cmd("privacy", **args, **_device(device))

    def notifications(self, device: str | None = None) -> list[dict]:
        """The notifications posted and showing."""
        return self.cmd("notifications", **_device(device)).get("notifications") or []

    def wait_notification(
        self, match: str | Predicate, *, timeout: float = 15, device: str | None = None
    ) -> dict:
        """The first notification whose title or text contains [match] (or that [match] selects)."""
        predicate = match if callable(match) else (
            lambda n: match in (n.get("title") or "") or match in (n.get("text") or "")
        )
        deadline = time.time() + timeout
        while True:
            for n in self.notifications(device):
                if predicate(n):
                    return n
            if time.time() > deadline:
                titles = [n.get("title") for n in self.notifications(device)]
                raise SimulatorError(f"no notification {match}; showing {titles}")
            self.cmd("wait", ms=1000, **_device(device))

    # -- plumbing ----------------------------------------------------------------------------------

    def _read(self) -> None:
        for line in self.process.stdout:
            line = line.strip()
            if not line.startswith("{"):
                continue
            try:
                message = json.loads(line)
            except ValueError:
                continue
            if self.verbose:
                print("<-", line[:400], file=sys.stderr)
            if "event" in message:
                with self._cond:
                    self._events.append(message)
                    self._cond.notify_all()
                self._dispatch.put(message)
            elif "id" in message:
                replies = self._pending.get(message["id"])
                if replies is not None:
                    replies.put(message)
        if isinstance(self.process, _StdioChannel):
            self.process.ended()
        with self._cond:
            self._cond.notify_all()
        # Commands waiting on a reply hear that the simulator is gone.
        for replies in list(self._pending.values()):
            replies.put({"ok": False, "error": f"the simulator exited ({self.process.poll()})"})

    def _run_handlers(self) -> None:
        while True:
            event = self._dispatch.get()
            if event is None:
                return
            for predicate, handler in list(self._handlers):
                try:
                    if predicate(event):
                        handler(event)
                except Exception as e:  # a failing handler must not stop the others
                    print(f"android_simulator: event handler failed: {e!r}", file=sys.stderr)


class _StdioChannel:
    """A peer's channel in the shape of the `Popen` a launched simulator has: [stdin] is what the
    peer writes commands to (its own stdout), [stdout] what it reads from (its own stdin)."""

    def __init__(self, inbound, outbound) -> None:
        self.stdin = outbound
        self.stdout = inbound
        self.args: list[str] = []
        self.returncode: int | None = None
        self._closed = threading.Event()

    def poll(self) -> int | None:
        return self.returncode

    def wait(self, timeout: float | None = None) -> int:
        self._closed.wait(timeout)
        return self.returncode or 0

    def kill(self) -> None:
        pass

    def ended(self) -> None:
        self.returncode = 0
        self._closed.set()


def _capture_file() -> str:
    """A fresh `--pcap` file under `$SIM_ARTIFACTS` (default `build/simulator/artifacts`)."""
    directory = os.path.join(
        os.path.abspath(os.environ.get("SIM_ARTIFACTS") or os.path.join("build", "simulator", "artifacts")),
        "network",
    )
    os.makedirs(directory, exist_ok=True)
    fd, path = tempfile.mkstemp(prefix="session-", suffix=".pcapng", dir=directory)
    os.close(fd)
    return path


def _predicate(match: str | Predicate) -> Predicate:
    if callable(match):
        return match
    return lambda e: e.get("event") == match


def _device(device: str | None) -> dict:
    return {"device": device} if device else {}


def _target(device: str | None, display: int | None) -> dict:
    """The `device` and `display` arguments a command takes; neither when not given."""
    where = _device(device)
    if display is not None:
        where["display"] = display
    return where


def _selectors(label: str | None, selector: dict) -> list[dict]:
    if label is None:
        return [selector]
    return [{"text": label}, {"desc": label}, {"textContains": label}, {"descContains": label}]


def _clear_of_bottom(node: dict, height: int) -> bool:
    """Whether [node]'s center is above the screen's bottom tenth (no bounds: assume so)."""
    bounds = node.get("bounds")
    if not bounds or len(bounds) != 4:
        return True
    return (bounds[1] + bounds[3]) / 2 <= height * 0.9


def _walk(node: Any, out: list[dict]) -> None:
    if isinstance(node, dict):
        if "bounds" in node:
            out.append(node)
        for value in node.values():
            _walk(value, out)
    elif isinstance(node, list):
        for value in node:
            _walk(value, out)
