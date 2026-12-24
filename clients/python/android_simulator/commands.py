"""Every control-channel command as a method: generated from
docs/schema/android-simulator-control.schema.json by scripts/control_protocol.py. Do not edit.

    sim.commands.node_at(x=10, y=20)
    sim.commands.screenshot(path="shot.png", display=1, device="watch")

Each method sends its arguments that are not None, and any others given as keywords, and
returns the reply's result. An argument named like a Python keyword or one of the method's own
parameters takes a trailing underscore (`from_`, `device_`)."""

from __future__ import annotations

from typing import Any


class Commands:
    """The commands of [sim], a `Simulator`."""

    def __init__(self, sim: Any) -> None:
        self._sim = sim

    def _send(
        self, cmd: str, given: dict, device: str | None, timeout: float, check: bool, args: dict
    ) -> Any:
        sent = {k: v for k, v in given.items() if v is not None}
        sent.update(args)
        if device:
            sent["device"] = device
        return self._sim.cmd(cmd, timeout=timeout, check=check, **sent)

    def info(
        self,
        *,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`info`: package, version, SDK, form factor, qualifiers, `round`, display size, `display` (as
        below), top activity; with `--launcher`, `surface` (`app`, `home`, `drawer`, `picker`). With
        `display`, `width`, `height`, `density` and `activity` are that display's
        """
        return self._send("info", {"display": display}, device, timeout, check, args)

    def ping(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`ping`: uptime
        """
        return self._send("ping", {}, device, timeout, check, args)

    def zoom(
        self,
        *,
        value: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`zoom`: the window's zoom; returns `scale`, the device and shown sizes, where the display is
        on screen (`screenX`, `screenY`) and `alwaysOnTop`. Errors with `--headless`
          value: `in`, `out`, `actual`, `fit`, `"75%"` or `0.75`
        """
        return self._send("zoom", {"value": value}, device, timeout, check, args)

    def wait(
        self,
        *,
        ms: Any = None,
        until: Any = None,
        quiet_ms: Any = None,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`wait`: lets the app run; with `"until":"still"`, until the screen (`display`'s, else the
        default display's) has stopped changing for `quietMs` (400), sampled at once and then once
        per quiet period (two equal frames prove it, so a screen already at rest answers after one
        quiet period), or `ms` (3000) has passed, answering `still`, `waitedMs` (the simulator's
        virtual clock) and `wallMs` (real time)
          ms: or `settleMs`
        """
        return self._send(
            "wait",
            {
                "ms": ms,
                "until": until,
                "quietMs": quiet_ms,
                "display": display,
            },
            device,
            timeout,
            check,
            args,
        )

    def screenshot(
        self,
        *,
        path: Any = None,
        display: Any = None,
        square: Any = None,
        app: Any = None,
        vision: Any = None,
        radius: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`screenshot`: PNG to `path`, else base64 in `png`; `"all"` writes one per display,
        `<path>-display<id>.png` beside `path`; a round display's is cropped to the circle unless
        `square`; on a split screen both halves, unless `app` asks for this app's alone; `vision`
        filters the image as a colour-vision deficiency or blurred vision sees it (`radius`: the
        blur's, in pixels)
          display: an id, or `"all"`
          vision: protanopia / deuteranopia / tritanopia / achromatopsia / blurred
        """
        return self._send(
            "screenshot",
            {
                "path": path,
                "display": display,
                "square": square,
                "app": app,
                "vision": vision,
                "radius": radius,
            },
            device,
            timeout,
            check,
            args,
        )

    def screenrecord(
        self,
        *,
        op: Any = None,
        path: Any = None,
        format: Any = None,
        fps: Any = None,
        max_seconds: Any = None,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`screenrecord`: records a display as `adb shell screenrecord` does: `start` writes an MP4
        (through the host's `ffmpeg` with `libx264`) or else an animated GIF to `path` (a `.gif`
        path is a GIF; the extension is made to match the format), `fps` times a second (MP4 15, GIF
        10, at most 60), until `stop` or `maxSeconds` (default 180, `0` for none) and a
        `screenrecord` event with `state` `stopped`; `status` (the default with no `path`) says
        whether one runs. One at a time; a quit finishes it. Answers `path`, `format`, `width`,
        `height`, `fps`, `elapsedMs` and `frames` (screens captured)
          op: start / stop / status
          format: auto / mp4 / gif
        """
        return self._send(
            "screenrecord",
            {
                "op": op,
                "path": path,
                "format": format,
                "fps": fps,
                "maxSeconds": max_seconds,
                "display": display,
            },
            device,
            timeout,
            check,
            args,
        )

    def capture(
        self,
        *,
        start: Any = None,
        until: Any = None,
        path: Any = None,
        quiet_ms: Any = None,
        max_ms: Any = None,
        poll_ms: Any = None,
        threshold: Any = None,
        tolerance: Any = None,
        max_frames: Any = None,
        contact_sheet: Any = None,
        columns: Any = None,
        thumb_width: Any = None,
        semantics: Any = None,
        trace: Any = None,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`capture`: the frames that change between a start and an end, as Capturing redraws
        describes: runs `start` (a command, `{"<cmd>":{…}}` or `{"cmd":…}`, a list of them, or
        `"now"`; a `wait`'s `ms`, an action's `settleMs` or a gesture still under way holds the next
        one while the capture samples), samples the screen every `pollMs` (16) of the simulator's
        clock and keeps a frame when its pixels changed (a channel by more than `tolerance`, on more
        than `threshold` of the pixels), until `until`: `"idle"` (the default: nothing changed for
        `quietMs`, 1000, and neither the main looper nor Compose has work due),
        `{"log":{"tag":…,"message":…}}`, `{"ms":…}`, `{"then":[…]}` (each action in turn once idle,
        then idle) or a list of them (whichever comes first; a time or a log line ends it whatever
        is left to run), or `maxMs` (15000). Writes `frame-NNN.png` (each with its metadata as PNG
        text), `contact-sheet.png` and `capture.json` to `path` (a directory); answers `frames`,
        `stoppedBy`, `clock` (`uptimeMs`, `wallMs`, `driftMs`, `lagStartMs`, `lagEndMs`, `ratio`),
        `actions`, `swaps`, `trace` and `frameList`: per frame `uptimeMs`, `sinceStartMs`, `wallMs`,
        `wallTime`, `clockLagMs`, `changedPixels`, `region`, `after` (the action before it),
        `afterInput`, the app's `trace` sections, and the semantics `added`, `removed`, `changed`,
        `moved` and `swaps` (capture.json has the nodes). Further commands wait until it ends
          trace: `app`, `all`, a prefix, or `false`
        """
        return self._send(
            "capture",
            {
                "start": start,
                "until": until,
                "path": path,
                "quietMs": quiet_ms,
                "maxMs": max_ms,
                "pollMs": poll_ms,
                "threshold": threshold,
                "tolerance": tolerance,
                "maxFrames": max_frames,
                "contactSheet": contact_sheet,
                "columns": columns,
                "thumbWidth": thumb_width,
                "semantics": semantics,
                "trace": trace,
                "display": display,
            },
            device,
            timeout,
            check,
            args,
        )

    def display_list(
        self,
        *,
        path: Any = None,
        display: Any = None,
        reset: Any = None,
        whole: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`displayList`: the frame as drawing operations (`displaylist/1`), a frontend redraws at its
        own scale; JSON to `path` (answering `ops` and `rasters` counts), else the frame itself. A
        display's images are sent once; `reset` sends them all again. A frame's `stream` and `seq`
        number a display's frames: a gap is a frame another reader took. `whole` is a frame of its
        own, every image in it, leaving the display's images as they were
        """
        return self._send(
            "displayList",
            {
                "path": path,
                "display": display,
                "reset": reset,
                "whole": whole,
            },
            device,
            timeout,
            check,
            args,
        )

    def hierarchy(
        self,
        *,
        flat: Any = None,
        format: Any = None,
        path: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`hierarchy`: windows → views and Compose semantics (via accessibility nodes): `cls`, `text`,
        `desc`, `resourceId`, `hint`, `state`, `bounds`, `flags`
          format: `uiautomator`: the active window as the `xml` of a device's `uiautomator dump`
          path: JSON written there
        """
        return self._send(
            "hierarchy",
            {
                "flat": flat,
                "format": format,
                "path": path,
            },
            device,
            timeout,
            check,
            args,
        )

    def composition(
        self,
        *,
        count: Any = None,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`composition`: the Compose tree (the Layout Inspector's): each Compose view's composables on
        screen, `name`, `file`, `line`, `package`, `lib` (a library's), `bounds`, `children`, and
        while counting `count`, the times each composed since counting began (per call site)
        """
        return self._send(
            "composition",
            {
                "count": count,
                "display": display,
            },
            device,
            timeout,
            check,
            args,
        )

    def data(
        self,
        *,
        kind: Any = None,
        record: Any = None,
        reset: Any = None,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`data`: compose-preview-daemon's data products, read off the screen by the daemon's own
        extractors (the jars in `lib-extractors/`, each a `DataExtractor` it finds by
        `ServiceLoader`, run in the app's classloader): without `kind`, `kinds`, each with its
        `schemaVersion`; with it, `roots`, one per Compose root on screen, each with its `name`, its
        `bounds` on screen and that kind's `payload` (as the daemon writes it, for example
        `layout/inspector`'s layout tree) or an `error`. A kind that accrues while the app runs
        (`compose/recomposition`) is recorded: `record` true starts it on each Compose root on
        screen (each root says whether it is: `recordingOn`), false stops it; while it records, a
        read answers with `recordingOn` and the payload since it started, or with `reset` since the
        last read
        """
        return self._send(
            "data",
            {
                "kind": kind,
                "record": record,
                "reset": reset,
                "display": display,
            },
            device,
            timeout,
            check,
            args,
        )

    def theme(
        self,
        *,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`theme`: the Material themes and fonts on screen, in compose-preview-daemon's
        `compose/theme` and `fonts/used` shapes: `themes`, each a `MaterialTheme` the layouts on
        screen were composed under (the most used first), with its `system` (`material3`,
        `material`, `wear-material3`, `wear-material`), `resolvedTokens` (`colorScheme` role to
        `#AARRGGBB`, `typography` role to its style, `shapes` role to its description), `nodes` and
        `bounds`; and `fonts.fonts`, each family, weight and style the text on screen resolved, with
        `uses` and a few `samples`
        """
        return self._send("theme", {"display": display}, device, timeout, check, args)

    def find(
        self,
        *,
        text: Any = None,
        text_contains: Any = None,
        desc: Any = None,
        desc_contains: Any = None,
        resource_id: Any = None,
        cls: Any = None,
        clickable: Any = None,
        selector: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`find`: matching nodes
        """
        return self._send(
            "find",
            {
                "text": text,
                "textContains": text_contains,
                "desc": desc,
                "descContains": desc_contains,
                "resourceId": resource_id,
                "cls": cls,
                "clickable": clickable,
                "selector": selector,
            },
            device,
            timeout,
            check,
            args,
        )

    def node_at(
        self,
        *,
        x: Any,
        y: Any,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`nodeAt`: the node drawn at that device pixel (the Layout Inspector's pick): the deepest one
        there in the top-most window, as `find` lists it; `null` where none is
        """
        return self._send(
            "nodeAt",
            {
                "x": x,
                "y": y,
                "display": display,
            },
            device,
            timeout,
            check,
            args,
        )

    def http(
        self,
        *,
        record: Any = None,
        clear: Any = None,
        exchange: Any = None,
        har: Any = None,
        netlog: Any = None,
        redact: Any = None,
        limit: Any = None,
        logcat: Any = None,
        replay: Any = None,
        replay_miss: Any = None,
        ignore_query_params: Any = None,
        match_body: Any = None,
        routes: Any = None,
        add_route: Any = None,
        clear_routes: Any = None,
        reset_replay: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`http`: the network inspector and replay / fault injection: `recording`, `hook`, `kept`,
        `replay`, `routes` and the newest `exchanges`; with `exchange`, that one's headers and
        bodies; with `har`, a HAR 1.2 file of all kept; with `netlog`, a Chrome NetLog of them and
        their sockets; with `logcat`, each exchange in logcat as it ends
          exchange: an id it listed
          har: a path
          netlog: a path
          redact: default true
          limit: default 50
          logcat: none / basic / headers / body
        """
        return self._send(
            "http",
            {
                "record": record,
                "clear": clear,
                "exchange": exchange,
                "har": har,
                "netlog": netlog,
                "redact": redact,
                "limit": limit,
                "logcat": logcat,
                "replay": replay,
                "replayMiss": replay_miss,
                "ignoreQueryParams": ignore_query_params,
                "matchBody": match_body,
                "routes": routes,
                "addRoute": add_route,
                "clearRoutes": clear_routes,
                "resetReplay": reset_replay,
            },
            device,
            timeout,
            check,
            args,
        )

    def db(
        self,
        *,
        name: Any = None,
        sql: Any = None,
        args_: Any = None,
        limit: Any = None,
        write: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`db`: the app's SQLite databases, as Android Studio's Database Inspector: with no `sql`,
        each database (the files in `databases/` and every one the app has open, in-memory ones as
        `:memory:`) with its tables, views and columns; with `sql`, the statement's `columns` and
        `rows` (blobs as `{"base64":…}`), run on the app's live connection when it has the database
        open, else on the file read-only. A statement that writes needs `write`, and then Room's
        invalidation trackers refresh so observed queries re-emit (below)
        """
        return self._send(
            "db",
            {
                "name": name,
                "sql": sql,
                "args": args_,
                "limit": limit,
                "write": write,
            },
            device,
            timeout,
            check,
            args,
        )

    def datastore(
        self,
        *,
        name: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`datastore`: the app's Preferences DataStore files (`files/datastore/*.preferences_pb`)
        decoded to JSON: each key's `type` and `value`, for every store or the one `name` names
        """
        return self._send("datastore", {"name": name}, device, timeout, check, args)

    def navigation(
        self,
        *,
        clear: Any = None,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`navigation`: live navigation state: `activity`, `activityBackStack`, `hook` (`hooked` /
        `skipped: …`), Jetpack Navigation `controllers` (their `graph.destinations`, `current`
        destination and `backStack`), active AndroidX `fragments`, and `coverage`
        (`destinationsVisited` / `destinationsTotal`, `unvisitedDestinations`, `activitiesVisited` /
        `activitiesTotal`, `fragmentsVisited`); `clear: true` resets visited counts
        """
        return self._send(
            "navigation",
            {
                "clear": clear,
                "display": display,
            },
            device,
            timeout,
            check,
            args,
        )

    def pcap(
        self,
        *,
        path: Any = None,
        stop: Any = None,
        summary: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`pcap`: a Wireshark capture of the app's TCP connections: `capturing`, `path`,
        `connections`, `packets`, `bytes`, `dropped`; with `summary`, `tshark`'s conversations and
        HTTP counts when it is installed
          path: starts a capture there
        """
        return self._send(
            "pcap",
            {
                "path": path,
                "stop": stop,
                "summary": summary,
            },
            device,
            timeout,
            check,
            args,
        )

    def inspector(
        self,
        *,
        open: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`inspector`: opens the window's Tools → Network or Layout Inspector for the person watching.
        Errors with `--headless`
          open: network / layout
        """
        return self._send("inspector", {"open": open}, device, timeout, check, args)

    def tap(
        self,
        *,
        text: Any = None,
        text_contains: Any = None,
        desc: Any = None,
        desc_contains: Any = None,
        resource_id: Any = None,
        cls: Any = None,
        clickable: Any = None,
        selector: Any = None,
        x: Any = None,
        y: Any = None,
        index: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`tap`: touch down/up at the point or the node's center
        """
        return self._send(
            "tap",
            {
                "text": text,
                "textContains": text_contains,
                "desc": desc,
                "descContains": desc_contains,
                "resourceId": resource_id,
                "cls": cls,
                "clickable": clickable,
                "selector": selector,
                "x": x,
                "y": y,
                "index": index,
            },
            device,
            timeout,
            check,
            args,
        )

    def long_press(
        self,
        *,
        duration_ms: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`longPress`:
        """
        return self._send("longPress", {"durationMs": duration_ms}, device, timeout, check, args)

    def swipe(
        self,
        *,
        x1: Any,
        y1: Any,
        x2: Any,
        y2: Any,
        duration_ms: Any = None,
        steps: Any = None,
        hold_ms: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`swipe`: `holdMs` holds still first, as a drag starts
        """
        return self._send(
            "swipe",
            {
                "x1": x1,
                "y1": y1,
                "x2": x2,
                "y2": y2,
                "durationMs": duration_ms,
                "steps": steps,
                "holdMs": hold_ms,
            },
            device,
            timeout,
            check,
            args,
        )

    def touch(
        self,
        *,
        action: Any,
        x: Any,
        y: Any,
        pointers: Any = None,
        pointer_index: Any = None,
        t: Any = None,
        history: Any = None,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`touch`: one pointer event, answered at once without settling: for relaying a person's
        touches as they happen (what the emulator gRPC endpoint of `--adb` sends)
          action: down / pointerDown / move / pointerUp / up / cancel
        """
        return self._send(
            "touch",
            {
                "action": action,
                "x": x,
                "y": y,
                "pointers": pointers,
                "pointerIndex": pointer_index,
                "t": t,
                "history": history,
                "display": display,
            },
            device,
            timeout,
            check,
            args,
        )

    def rotary(
        self,
        *,
        delta: Any = None,
        count: Any = None,
        interval_ms: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`rotary`: turns a watch's crown: rotary-encoder `ACTION_SCROLL`s to the focused view;
        negative scrolls down. The scroll animates: `wait` a second or two before a `screenshot`
          delta: default -1
          count: default 1
          interval_ms: default 20
        """
        return self._send(
            "rotary",
            {
                "delta": delta,
                "count": count,
                "intervalMs": interval_ms,
            },
            device,
            timeout,
            check,
            args,
        )

    def touchpad(
        self,
        *,
        gesture: Any = None,
        x1: Any = None,
        y1: Any = None,
        x2: Any = None,
        y2: Any = None,
        x: Any = None,
        y: Any = None,
        duration_ms: Any = None,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`touchpad`: a stroke on the AI glasses' touchpad, in its coordinates (X 0–1541, Y 0–296):
        `SOURCE_TOUCH_NAVIGATION` events to the focused view, by default on the glasses' display
        (see Form factors)
          gesture: tap / swipe_forward / swipe_backward / swipe_up / swipe_down
          duration_ms: 150, a tap 50
        """
        return self._send(
            "touchpad",
            {
                "gesture": gesture,
                "x1": x1,
                "y1": y1,
                "x2": x2,
                "y2": y2,
                "x": x,
                "y": y,
                "durationMs": duration_ms,
                "display": display,
            },
            device,
            timeout,
            check,
            args,
        )

    def key(
        self,
        *,
        key: Any = None,
        long_press: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`key`: key down/up; with `--launcher`, `HOME` goes home, as the window manager takes it
        before the app; `POWER`, `SLEEP` and `WAKEUP` are the screen's
          key: `"BACK"`, `"ENTER"`, a code, or an array of them
        """
        return self._send(
            "key",
            {
                "key": key,
                "longPress": long_press,
            },
            device,
            timeout,
            check,
            args,
        )

    def back(
        self,
        *,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`back`: Back, as the system delivers it (see Back); `key BACK` and `adb shell input keyevent
        KEYCODE_BACK` do the same. The reply's `via` says how: `key`, `OnBackInvokedCallback`,
        `Activity.finish` or `system`
        """
        return self._send("back", {"display": display}, device, timeout, check, args)

    def text(
        self,
        *,
        text: Any,
        replace: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`text`: types into the focused field; with `replace: true` what the field held goes first: a
        `TextView` is emptied, any other field (a Compose text field, the device browser's page) is
        sent select-all and delete as a hardware keyboard's Ctrl+A and Delete, a frame apart so a
        field whose state the app holds takes the selection first (`cleared`: `editable` or `keys`)
        """
        return self._send("text", {"text": text, "replace": replace}, device, timeout, check, args)

    def split(
        self,
        *,
        package: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`split`: of several apps on a device: this app and the one `package` names share the screen,
        this one first; `off` gives this one the whole screen again. Returns this app's `split` and
        `display`
        """
        return self._send("split", {"package": package}, device, timeout, check, args)

    def foreground(
        self,
        *,
        package: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`foreground`: of several apps on a device: this app, or the one `package` names, comes on
        the device's screen and the one there goes to the background; returns the `package` and
        `onScreen`
        """
        return self._send("foreground", {"package": package}, device, timeout, check, args)

    def launch(
        self,
        *,
        display: Any = None,
        saved_state: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`launch`: starts the launcher activity; with `--launcher`, as tapping its icon: a running
        app's task comes forward; after a `kill`, the task is re-created from its saved state
        """
        return self._send(
            "launch",
            {
                "display": display,
                "savedState": saved_state,
            },
            device,
            timeout,
            check,
            args,
        )

    def force_stop(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`forceStop`: destroys every activity and service and cancels notifications (see adb)
        """
        return self._send("forceStop", {}, device, timeout, check, args)

    def clear_data(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`clearData`: `forceStop`, deletes the app's data and external files, resets permissions
        """
        return self._send("clearData", {}, device, timeout, check, args)

    def kill(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`kill`: the system killing the app in the background: state saved, activities and services
        gone, the task re-created from the state on the next start (see Saved state and process
        death)
        """
        return self._send("kill", {}, device, timeout, check, args)

    def recreate(
        self,
        *,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`recreate`: re-creates the top activity from its saved state, as an unhandled configuration
        change
        """
        return self._send("recreate", {"display": display}, device, timeout, check, args)

    def saved_state(
        self,
        *,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`savedState`: the top activity's instance state: `bundle` (JSON), `bytes`, and `savedState`
        (base64) for a later `startActivity`
        """
        return self._send("savedState", {"display": display}, device, timeout, check, args)

    def finish(
        self,
        *,
        display: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`finish`: finishes the top activity without a key press
        """
        return self._send("finish", {"display": display}, device, timeout, check, args)

    def activities(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`activities`: the back stack, each activity with its `display`
        """
        return self._send("activities", {}, device, timeout, check, args)

    def start_activity(
        self,
        *,
        intent: Any,
        force_stop: Any = None,
        display: Any = None,
        saved_state: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`startActivity`: deep links resolve through the manifest's real intent filters; `display`
        launches there, as `ActivityOptions.setLaunchDisplayId` does; the target's `launchMode` and
        the flags decide the stack (launch modes); `savedState` (base64, from `savedState`) creates
        a new instance from that state
        """
        return self._send(
            "startActivity",
            {
                "intent": intent,
                "forceStop": force_stop,
                "display": display,
                "savedState": saved_state,
            },
            device,
            timeout,
            check,
            args,
        )

    def start_service(
        self,
        *,
        intent: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`startService`:
        """
        return self._send("startService", {"intent": intent}, device, timeout, check, args)

    def stop_service(
        self,
        *,
        intent: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`stopService`:
        """
        return self._send("stopService", {"intent": intent}, device, timeout, check, args)

    def bind_service(
        self,
        *,
        intent: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`bindService`: `onBind`, reports the binder's interface
        """
        return self._send("bindService", {"intent": intent}, device, timeout, check, args)

    def unbind_service(
        self,
        *,
        intent: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`unbindService`: `onBind`, reports the binder's interface
        """
        return self._send("unbindService", {"intent": intent}, device, timeout, check, args)

    def services(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`services`: running services, started/bound state, foreground notification
        """
        return self._send("services", {}, device, timeout, check, args)

    def broadcast(
        self,
        *,
        intent: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`broadcast`: runtime-registered and manifest receivers; reports who received it
        """
        return self._send("broadcast", {"intent": intent}, device, timeout, check, args)

    def notifications(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`notifications`: what the app posted, with keys and extras; tap, act on, reply to or dismiss
        one (any form factor)
        """
        return self._send("notifications", {}, device, timeout, check, args)

    def notification(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`notification`: what the app posted, with keys and extras; tap, act on, reply to or dismiss
        one (any form factor)
        """
        return self._send("notification", {}, device, timeout, check, args)

    def query(
        self,
        *,
        uri: Any,
        projection: Any = None,
        selection: Any = None,
        args_: Any = None,
        sort: Any = None,
        limit: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`query`: a content provider query
        """
        return self._send(
            "query",
            {
                "uri": uri,
                "projection": projection,
                "selection": selection,
                "args": args_,
                "sort": sort,
                "limit": limit,
            },
            device,
            timeout,
            check,
            args,
        )

    def content(
        self,
        *,
        op: Any,
        uri: Any,
        values: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`content`: provider reads and writes; `values` is `{"col":value}` or
        `{"col":{"type":"long","value":1}}`
          op: query / insert / update / delete
        """
        return self._send(
            "content",
            {
                "op": op,
                "uri": uri,
                "values": values,
            },
            device,
            timeout,
            check,
            args,
        )

    def settings(
        self,
        *,
        op: Any,
        namespace: Any,
        key: Any,
        value: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`settings`: `Settings.*`; a put the system acts on is applied (below)
          op: get / put / delete
          namespace: system / secure / global
        """
        return self._send(
            "settings",
            {
                "op": op,
                "namespace": namespace,
                "key": key,
                "value": value,
            },
            device,
            timeout,
            check,
            args,
        )

    def network(
        self,
        *,
        mode: Any = None,
        wifi: Any = None,
        bluetooth: Any = None,
        data: Any = None,
        mobile: Any = None,
        wifi_when_charging: Any = None,
        airplane: Any = None,
        metered: Any = None,
        cellular: Any = None,
        down_kbps: Any = None,
        up_kbps: Any = None,
        latency_ms: Any = None,
        kbps: Any = None,
        block: Any = None,
        lan_hosts: Any = None,
        data_saver: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`network`: the networks, radios and the app's real traffic (below); returns the state
          mode: wifi / cellular / ethernet / vpn / captive / bluetooth / wear / offline
          bluetooth: the Bluetooth radio
          mobile: none / off / auto / on
          wifi_when_charging: a `wear` watch on a charger prefers Wi-Fi to Bluetooth
          cellular: `5g` / `lte` / `3g` / `2g`
          block: hosts
          lan_hosts: name → address
        """
        return self._send(
            "network",
            {
                "mode": mode,
                "wifi": wifi,
                "bluetooth": bluetooth,
                "data": data,
                "mobile": mobile,
                "wifiWhenCharging": wifi_when_charging,
                "airplane": airplane,
                "metered": metered,
                "cellular": cellular,
                "downKbps": down_kbps,
                "upKbps": up_kbps,
                "latencyMs": latency_ms,
                "kbps": kbps,
                "block": block,
                "lanHosts": lan_hosts,
                "dataSaver": data_saver,
            },
            device,
            timeout,
            check,
            args,
        )

    def network_security(
        self,
        *,
        host: Any = None,
        enforce: Any = None,
        user_certificates: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`networkSecurity`: the app's network security config (`source`, `base`, `domainConfigs`,
        `debugOverrides`), the cleartext requests it refused (`enforcement`) and the handshakes its
        trust anchors and pins refused (`trust`); with `host`, which configuration each host gets
        and whether it may use cleartext; with `userCertificates`, the device's user-installed CAs
          host: a name, or a list
          user_certificates: PEM or DER files
        """
        return self._send(
            "networkSecurity",
            {
                "host": host,
                "enforce": enforce,
                "userCertificates": user_certificates,
            },
            device,
            timeout,
            check,
            args,
        )

    def hosts(
        self,
        *,
        allow: Any = None,
        deny: Any = None,
        forget: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`hosts`: answered by the CLI, with `--desktop --host-approval`: the hosts the sandboxed app
        asked for off `--allow-host` this session (`state` `pending` / `granted` / `denied`, `by`,
        `port`, the proxy's `connections` and `refused`); `allow` lets one through for the session
        (its subdomains too) and answers the connections waiting on it, `deny` refuses it, `forget`
        asks again next time (below); on sim.coo.ee, the operator's, for an app whose config sets
        `hostApproval` (SIMULATOR_SERVICE.md)
          allow: a host, or a list
          deny: a host, or a list
          forget: a host, or a list
        """
        return self._send(
            "hosts",
            {
                "allow": allow,
                "deny": deny,
                "forget": forget,
            },
            device,
            timeout,
            check,
            args,
        )

    def wifi(
        self,
        *,
        op: Any,
        networks: Any = None,
        ssid: Any = None,
        bssid: Any = None,
        rssi: Any = None,
        answer: Any = None,
        policy: Any = None,
        request_id: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`wifi`: access points in range, the one associated with, and the app's peer-to-peer requests
          op: status / scan / connect / disconnect / request
        """
        return self._send(
            "wifi",
            {
                "op": op,
                "networks": networks,
                "ssid": ssid,
                "bssid": bssid,
                "rssi": rssi,
                "answer": answer,
                "policy": policy,
                "requestId": request_id,
            },
            device,
            timeout,
            check,
            args,
        )

    def bluetooth(
        self,
        *,
        op: Any,
        address: Any = None,
        name: Any = None,
        rssi: Any = None,
        service_uuids: Any = None,
        service_data: Any = None,
        manufacturer_data: Any = None,
        gatt: Any = None,
        characteristic: Any = None,
        value: Any = None,
        profiles: Any = None,
        uuids: Any = None,
        rfcomm: Any = None,
        socket: Any = None,
        battery: Any = None,
        level: Any = None,
        answer: Any = None,
        policy: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`bluetooth`: the adapter, its enable dialog, peripherals in range and a GATT server behind
        each, classic audio devices (headphones) connecting over A2DP and HFP, and RFCOMM sockets to
        them (below)
          op: status / enable / disable / request / advertise / found / remove / bond / unbond /
            connect / battery / rfcomm / rfcommClose / notify / disconnect
        """
        return self._send(
            "bluetooth",
            {
                "op": op,
                "address": address,
                "name": name,
                "rssi": rssi,
                "serviceUuids": service_uuids,
                "serviceData": service_data,
                "manufacturerData": manufacturer_data,
                "gatt": gatt,
                "characteristic": characteristic,
                "value": value,
                "profiles": profiles,
                "uuids": uuids,
                "rfcomm": rfcomm,
                "socket": socket,
                "battery": battery,
                "level": level,
                "answer": answer,
                "policy": policy,
            },
            device,
            timeout,
            check,
            args,
        )

    def usb(
        self,
        *,
        op: Any,
        vendor_id: Any = None,
        product_id: Any = None,
        manufacturer: Any = None,
        product: Any = None,
        serial: Any = None,
        device_class: Any = None,
        permission: Any = None,
        storage: Any = None,
        device_: Any = None,
        policy: Any = None,
        answer: Any = None,
        request_id: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`usb`: USB devices plugged in and out, the system's open-with and permission dialogs, and a
        mass-storage device's removable volume (below)
          op: status / attach / detach / request
          storage: `{label, dir?, uuid?}`
        """
        return self._send(
            "usb",
            {
                "op": op,
                "vendorId": vendor_id,
                "productId": product_id,
                "manufacturer": manufacturer,
                "product": product,
                "serial": serial,
                "deviceClass": device_class,
                "permission": permission,
                "storage": storage,
                "device": device_,
                "policy": policy,
                "answer": answer,
                "requestId": request_id,
            },
            device,
            timeout,
            check,
            args,
        )

    def instrument(
        self,
        *,
        op: Any = None,
        run: Any = None,
        component: Any = None,
        apk: Any = None,
        classes: Any = None,
        target: Any = None,
        arguments: Any = None,
        package: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`instrument`: an instrumentation APK beside the app (`am instrument`), as a device tool's
        helper is run: `start` runs `component` from `apk`, its classes already converted to a JVM
        jar in `classes`, in a class loader and with a context of its own while the app stays up. It
        must instrument its own package, or with `target` another beside the app (its `package`,
        `apk` and `classes`). Each `sendStatus` and the result arrive as `instrumentation` events
        (`run`, `kind` `status` / `finished`, `code`, `results`). `stop` ends a package's runs
        (`stopped`); `list` gives those going (`runs`). The adb device sends it
          op: list / start / stop, default "list"
          run: the caller's id for the run, which its events carry (`start`)
          component: `package/class` (`start`)
          target: `{package, apk, classes}`: the package it instruments, when not its own
          arguments: `{key: string}`
          package: whose runs to end (`stop`)
        """
        return self._send(
            "instrument",
            {
                "op": op,
                "run": run,
                "component": component,
                "apk": apk,
                "classes": classes,
                "target": target,
                "arguments": arguments,
                "package": package,
            },
            device,
            timeout,
            check,
            args,
        )

    def device_process(
        self,
        *,
        op: Any = None,
        run: Any = None,
        class_: Any = None,
        classes: Any = None,
        arguments: Any = None,
        properties: Any = None,
        environment: Any = None,
        files: Any = None,
        code: Any = None,
        data: Any = None,
        end: Any = None,
        child: Any = None,
        stdout: Any = None,
        stderr: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`deviceProcess`: a program run beside the app as `app_process` runs one on a device: `start`
        calls the `main` of `class` with `arguments`, its `classes` (JVM jars, converted already) in
        a class loader and on threads of its own. `System.exit`, the standard streams, the main
        looper and child processes are the run's, not the simulator's; `files` maps a device
        directory to the host's. It arrives as `deviceProcess` events (`run`, `kind`): `stdout` /
        `stderr` with `data` (base64), `child` (a `command` it runs, which `child` commands answer:
        its output as it is written, then its `code`), `childInput` (`data`, `end`, or `kill`), and
        `exit` with its `code`. `input` writes to its standard input, `stop` kills it (`stopped`),
        `list` gives those going (`runs`). The adb device sends it
          op: list / start / stop / input / child, default "list"
          run: the caller's id for the run, which its events carry
          class_: the class whose `main` to call (`start`)
          classes: `[path]` (`start`)
          arguments: `[string]` (`start`)
          properties: system properties it reads (`start`)
          environment: `{name: value}` (`start`)
          files: `{device directory: host directory}` (`start`)
          code: its exit code (`stop`), or a child's once it has ended (`child`)
          data: base64, for its standard input (`input`)
          end: ends its standard input (`input`)
          child: the child answered (`child`)
          stdout: base64, what the child wrote since the last (`child`)
          stderr: base64, what the child wrote since the last (`child`)
        """
        return self._send(
            "deviceProcess",
            {
                "op": op,
                "run": run,
                "class": class_,
                "classes": classes,
                "arguments": arguments,
                "properties": properties,
                "environment": environment,
                "files": files,
                "code": code,
                "data": data,
                "end": end,
                "child": child,
                "stdout": stdout,
                "stderr": stderr,
            },
            device,
            timeout,
            check,
            args,
        )

    def local_socket(
        self,
        *,
        op: Any,
        name: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`localSocket`: the device's local sockets (`LocalServerSocket`), each a Unix domain socket
        of the host's: `find` gives the `path` of the one a server listens on (null when none does),
        `reserve` a path for the caller to listen on, where the device's connections to the name
        then go, and `release` ends that. The adb device sends it for `adb forward` and `adb
        reverse`
          op: find / reserve / release
          name: as adb writes it: `localabstract:<name>`, `localreserved:` or `localfilesystem:`
        """
        return self._send("localSocket", {"op": op, "name": name}, device, timeout, check, args)

    def logcat(
        self,
        *,
        op: Any,
        filters: Any = None,
        default: Any = None,
        regex: Any = None,
        tail: Any = None,
        since: Any = None,
        generation: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`logcat`: the app's `android.util.Log`, as `threadtime` `lines` and as `entries` (`time`,
        `level`, `tag`, `message`, `pid`); `follow` streams each as a `log` event. A `dump`'s `next`
        is the `since` to ask with next time, for only what was logged after; send back its
        `generation` too (the log's clears) so that a clear since is noticed however far the log has
        grown again (`reset: true`, and the entries are from its start): how the viewer and the
        desktop window's Logcat poll without taking `adb logcat`'s follower
          op: dump / clear / follow / stop
          filters: `{tag: level}`
          default: level
        """
        return self._send(
            "logcat",
            {
                "op": op,
                "filters": filters,
                "default": default,
                "regex": regex,
                "tail": tail,
                "since": since,
                "generation": generation,
            },
            device,
            timeout,
            check,
            args,
        )

    def errors(
        self,
        *,
        op: Any = None,
        max: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`errors`: the run's error report: each distinct error once, with its `count`, as `errors`
        (`source`, `area`, `message`, `count`). `source` is `simulator` (what the simulator refused
        or failed to do for the app: a library that would not load, an API with nothing behind it),
        `network` (a host the app could not resolve or reach) or `app` (its own error and fatal
        logs, Java's and native code's, and its uncaught exceptions). Also `counts` per source,
        `dropped` (past the cap), and `summary`, the lines the simulator prints at the end of the
        run. `clear` starts the report again. See SIMULATOR_ERRORS.md
          op: list / clear, default "list"
        """
        return self._send("errors", {"op": op, "max": max}, device, timeout, check, args)

    def service_stubs(
        self,
        *,
        op: Any = None,
        max: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`serviceStubs`: the system-service calls nothing answered: each method of a system service
        that Robolectric's `ServiceManager` answers from an empty proxy (null, zero or false) and
        the app reached, once, with its `count`, as `stubs` (`service`, `interface`, `method`,
        `returns`, `count`), the most called first. Also `methods`, `calls`, `services` (how many
        such services the app has asked for) and `truncated`. A call a shadow or a stand-in answers
        is not listed. `clear` starts the counts again. See SIMULATOR_ERRORS.md
          op: list / clear, default "list"
        """
        return self._send("serviceStubs", {"op": op, "max": max}, device, timeout, check, args)

    def leaks(
        self,
        *,
        op: Any = None,
        wait: Any = None,
        hprof: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`leaks`: the leak detector: `retained` (each `key`, `className`, `description`, `ageMs`),
        `pending`, `analyzing`, `analyses`, the `leaks` found so far by signature, `libraryLeaks`
        and the `last` analysis. `analyze` dumps the heap and runs Shark; with `wait`, the reply is
        the analysis (`applicationLeaks`, `libraryLeaks`, each with its leak `trace`), and otherwise
        it comes as a `leaks` event
          op: status / analyze / clear, default "status"
          wait: with `analyze`
          hprof: a path to keep the dump
        """
        return self._send(
            "leaks",
            {
                "op": op,
                "wait": wait,
                "hprof": hprof,
            },
            device,
            timeout,
            check,
            args,
        )

    def strict_mode(
        self,
        *,
        op: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`strictMode`: StrictMode's violations under `--strict-mode` (or since `enable`): `enabled`,
        `total`, and `violations` (each `type`, `message`, `thread`, `count`, `stack`), grouped by
        kind and stack
          op: list / clear / enable, default "list"
        """
        return self._send("strictMode", {"op": op}, device, timeout, check, args)

    def files(
        self,
        *,
        op: Any,
        path: Any,
        to: Any = None,
        from_: Any = None,
        text: Any = None,
        base64: Any = None,
        recursive: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`files`: the app's storage; every answer carries `hostPath`
          op: list / read / write / mkdir / delete / pull / push
        """
        return self._send(
            "files",
            {
                "op": op,
                "path": path,
                "to": to,
                "from": from_,
                "text": text,
                "base64": base64,
                "recursive": recursive,
            },
            device,
            timeout,
            check,
            args,
        )

    def getprop(
        self,
        *,
        name: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`getprop`: `ro.build.*`, `ro.product.*` and a few more, from `Build`
        """
        return self._send("getprop", {"name": name}, device, timeout, check, args)

    def package(
        self,
        *,
        filter: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`package`: version, APK path, data dir, permission state / the one package
        """
        return self._send("package", {"filter": filter}, device, timeout, check, args)

    def packages(
        self,
        *,
        filter: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`packages`: version, APK path, data dir, permission state / the one package
        """
        return self._send("packages", {"filter": filter}, device, timeout, check, args)

    def shell(
        self,
        *,
        command: Any = None,
        args_: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`shell`: runs the equivalent command; replies `{command, result}`
          command: an adb shell line
          args_: its argv
        """
        return self._send(
            "shell",
            {
                "command": command,
                "args": args_,
            },
            device,
            timeout,
            check,
            args,
        )

    def components(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`components`: the manifest's activities, services, receivers, providers
        """
        return self._send("components", {}, device, timeout, check, args)

    def permissions(
        self,
        *,
        policy: Any = None,
        grant: Any = None,
        deny: Any = None,
        answer: Any = None,
        request_id: Any = None,
        reset: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`permissions`: how the app's runtime permission requests are answered (below); `grant` /
        `deny` also apply now (a deny revokes); `answer` answers a request waiting under `ask`.
        Returns the policy, the per-permission answers, the waiting requests, the state of each
        requested permission, and which show a rationale or are denied for good
          policy: grant / deny / ask
          deny: permission names
        """
        return self._send(
            "permissions",
            {
                "policy": policy,
                "grant": grant,
                "deny": deny,
                "answer": answer,
                "requestId": request_id,
                "reset": reset,
            },
            device,
            timeout,
            check,
            args,
        )

    def app_settings(
        self,
        *,
        set: Any = None,
        channels: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`appSettings`: the app's settings a device's Settings changes, each as the app reads it, and
        its channels' importance; `set` and `channels` change them, as the user does in Settings,
        and the reply names what `changed` (below)
          set: `{"<setting>": true | false}`
          channels: `{"<id>": "none" | "min" | "low" | "default" | "high"}`
        """
        return self._send(
            "appSettings",
            {
                "set": set,
                "channels": channels,
            },
            device,
            timeout,
            check,
            args,
        )

    def roles(
        self,
        *,
        grant: Any = None,
        revoke: Any = None,
        policy: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`roles`: the app as the default for those roles, as the user picks one in Settings
        (`isRoleHeld`, `getRoleHolders`, and for SMS and the dialer
        `Telephony.Sms.getDefaultSmsPackage` and `TelecomManager.getDefaultDialerPackage`); `policy`
        is how the app's next `RoleManager.createRequestRoleIntent` is answered (`cancel` by
        default; never for the home role, which is `--home`'s). Replies `held`, `available` and
        `policy`
          revoke: a role or a list: `sms`, `dialer`, `browser`, `assistant`, `call_screening`,
            `call_redirection`, or `android.app.role.<NAME>`
          policy: `grant` | `cancel`
        """
        return self._send(
            "roles",
            {
                "grant": grant,
                "revoke": revoke,
                "policy": policy,
            },
            device,
            timeout,
            check,
            args,
        )

    def sms(
        self,
        *,
        from_: Any = None,
        body: Any = None,
        clear: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`sms`: a text message from `from` arrives, as a network delivers one in 3GPP PDUs:
        `SMS_DELIVER` to the default SMS app (`roles`), which stores it itself, or straight into the
        inbox otherwise, and `SMS_RECEIVED` to an app that holds `RECEIVE_SMS`. Replies `received`
        and `sent`: what the app sent through `SmsManager`, each reported sent (`RESULT_OK`) and
        delivered (a status report) to its pending intents; `clear` empties the list. The Telephony
        provider (`content://sms`, `content://mms`, `content://mms-sms`: messages, parts,
        conversations and canonical addresses) is in memory
          from_: a number; `+15550100` by default
        """
        return self._send(
            "sms",
            {
                "from": from_,
                "body": body,
                "clear": clear,
            },
            device,
            timeout,
            check,
            args,
        )

    def camera(
        self,
        *,
        image: Any = None,
        video: Any = None,
        loop: Any = None,
        frame: Any = None,
        live: Any = None,
        size: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`camera`: what the phone's cameras see. A phone has a back camera (`0`) and a front one
        (`1`, mirrored) for Camera2, CameraX and the old `Camera` API: a preview surface gets the
        scene at 15 frames a second, an `ImageReader` gets it as YUV, JPEG or RGBA images (a barcode
        scanner decodes a QR code shown here), autofocus locks, and a picture is the scene as a
        JPEG. The app starting to stream from a camera is a `camera` event (`state` `open`,
        `camera`, `facing`), and all of it stopping for a second is one with `state` `closed`: the
        browser viewer then asks the person whether to use their own camera (and the browser asks
        its permission), and the desktop app asks whether to use the computer's (through `ffmpeg`);
        either sends `frame`s only while the app streams. Replies `cameras`, `scene` (`live` for a
        feed), `video` (`frames`, `durationMs`, `loop`), `inUse`, `size`, `frames`, `images`
        (`acquired`, `released`) and `streaming` (each repeating request's targets). A code to scan
        should fill less of the frame (`size` 0.4) than an app's scan window
          image: a PNG or JPEG path; `null` or empty for the test card
          video: a video path, decoded by the host's `ffmpeg`: up to 60 s, its frame for each moment
            of the device's clock
          loop: with `video`; `false` holds its last frame
          frame: a JPEG or PNG as `{"base64": …}`: a live feed's next frame
          live: `false`: the feed stopped, back to the scene before it
          size: the scene's share of the frame, 0 to 1
        """
        return self._send(
            "camera",
            {
                "image": image,
                "video": video,
                "loop": loop,
                "frame": frame,
                "live": live,
                "size": size,
            },
            device,
            timeout,
            check,
            args,
        )

    def microphone(
        self,
        *,
        tone: Any = None,
        audio: Any = None,
        loop: Any = None,
        samples: Any = None,
        rate: Any = None,
        live: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`microphone`: what the phone's microphone hears, on the device's clock: an `AudioRecord`
        reads it at its own rate, channels and encoding, and a `MediaRecorder` records it into its
        file. The app starting to record is a `microphone` event (`state` `open`), and all of it
        stopping for a second is one with `state` `closed`: the browser viewer then asks the person
        whether to use their own microphone (and the browser asks its permission), and the desktop
        app asks whether to use the computer's (through `ffmpeg`); either sends `samples` only while
        the app records. A live feed that falls behind is heard as silence. Replies `source`
        (`silence`, `tone`, `audio` or `live`), `tone`, `durationMs` and `loop` (for `audio`),
        `liveMs` and `bufferedMs` (for `live`), `inUse` and `recording`
          tone: a sine wave's frequency in Hz; `0` for silence
          audio: a sound file's path, decoded by the host's `ffmpeg`; `null` or empty for silence
          loop: with `audio`; `false` is silence after it
          samples: 16-bit little-endian mono PCM as `{"base64": …}`: a live feed's next samples
          rate: `samples`' rate, 8000 to 192000; default 48000
          live: `false`: the feed stopped, back to the sound before it
        """
        return self._send(
            "microphone",
            {
                "tone": tone,
                "audio": audio,
                "loop": loop,
                "samples": samples,
                "rate": rate,
                "live": live,
            },
            device,
            timeout,
            check,
            args,
        )

    def toasts(
        self,
        *,
        clear: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`toasts`: the toasts the app showed, oldest first, each with its `text` (null for a custom
        view), `duration` (`short` / `long`) and `time`; the last 50 are kept. Each is also a
        `toast` event as it shows. Robolectric draws no toast window, so neither a screenshot nor
        the hierarchy has one
        """
        return self._send("toasts", {"clear": clear}, device, timeout, check, args)

    def biometric(
        self,
        *,
        policy: Any = None,
        answer: Any = None,
        request_id: Any = None,
        enrolled: Any = None,
        secure: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`biometric`: the biometric prompt and the device-credential confirmation (below); `enrolled`
        and `secure` set what `BiometricManager` and `KeyguardManager` report
          policy: ask / succeed / cancel
          answer: `succeed` / `fail` / `cancel` / `negative` / `lockout` / an error code
        """
        return self._send(
            "biometric",
            {
                "policy": policy,
                "answer": answer,
                "requestId": request_id,
                "enrolled": enrolled,
                "secure": secure,
            },
            device,
            timeout,
            check,
            args,
        )

    def speech(
        self,
        *,
        policy: Any = None,
        text: Any = None,
        cancel: Any = None,
        request_id: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`speech`: answers `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` with what was "said"
          policy: ask / cancel
          text: a string or several
        """
        return self._send(
            "speech",
            {
                "policy": policy,
                "text": text,
                "cancel": cancel,
                "requestId": request_id,
            },
            device,
            timeout,
            check,
            args,
        )

    def credentials(
        self,
        *,
        policy: Any = None,
        answer: Any = None,
        request_id: Any = None,
        save: Any = None,
        forget: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`credentials`: Credential Manager's sign-in and save requests (API 34+), and the saved
        passwords; with Play services, passkeys go to Google Password Manager's sheets (below), and
        enabled third-party providers' entries join them (below)
          policy: auto / ask / cancel
          answer: `continue`, `{"credentialId"}`, `anotherDevice`, `scanned`, `saveAnotherWay`,
            `{"provider"}`, `{"entry"}`, `reset`, `{"id","password"}`, `{"type","data"}`, `google`,
            `save`, `none`, `cancel`
          save: `{"id","password"}`
        """
        return self._send(
            "credentials",
            {
                "policy": policy,
                "answer": answer,
                "requestId": request_id,
                "save": save,
                "forget": forget,
            },
            device,
            timeout,
            check,
            args,
        )

    def restore_credential(
        self,
        *,
        action: Any = None,
        package: Any = None,
        asset_links: Any = None,
        asset_links_mode: Any = None,
        large_blob: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`restoreCredential`: Restore Credentials' restore keys, one per app, each with its create's
        Digital Asset Links result, the asset-links mode and copies, and the recent calls (below);
        `clear` deletes the app's key, as an uninstall does; `assetLinks` supplies `assetlinks.json`
        copies read instead of the network; `largeBlob: false` plays Play services older than 26.43,
        which ignores the WebAuthn `largeBlob` extension (below)
          action: state / clear
          asset_links: `rp.id` → statement list, `null` removes
          asset_links_mode: report / enforce / off
          large_blob: `true` / `false`
        """
        return self._send(
            "restoreCredential",
            {
                "action": action,
                "package": package,
                "assetLinks": asset_links,
                "assetLinksMode": asset_links_mode,
                "largeBlob": large_blob,
            },
            device,
            timeout,
            check,
            args,
        )

    def passkeys(
        self,
        *,
        add: Any = None,
        other_device: Any = None,
        locked: Any = None,
        timeout_: Any = None,
        asset_links: Any = None,
        delete: Any = None,
        clear: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`passkeys`: Google Password Manager's passkeys (never their private keys), a nearby phone's
        for the QR code, and the `assetlinks.json` copies read instead of the network (below); `add`
        seeds one as if made on another phone, `delete` removes one, `clear` all; `otherDevice` puts
        a phone nearby to scan the QR code; `locked` and `timeout` give GPM's own failures
          add: `{rpId, userId?, userName?, displayName?, account?, otherDevice?}`
          other_device: `true` / `false`
          locked: `true` / `false`
          timeout_: `true`: the next create
          asset_links: `rp.id` → statement list, `null` removes
          delete: a credential id
        """
        return self._send(
            "passkeys",
            {
                "add": add,
                "otherDevice": other_device,
                "locked": locked,
                "timeout": timeout_,
                "assetLinks": asset_links,
                "delete": delete,
                "clear": clear,
            },
            device,
            timeout,
            check,
            args,
        )

    def blockstore(
        self,
        *,
        action: Any = None,
        key: Any = None,
        value: Any = None,
        base64: Any = None,
        cloud: Any = None,
        available: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`blockstore`: Block Store's entries; `put` `cloud: true` stores one as
        `setShouldBackupToCloud(true)`; `e2ee` is end-to-end encrypted backup's availability, which
        Restore Credentials shares
          action: state / put / delete / e2ee / clear
        """
        return self._send(
            "blockstore",
            {
                "action": action,
                "key": key,
                "value": value,
                "base64": base64,
                "cloud": cloud,
                "available": available,
            },
            device,
            timeout,
            check,
            args,
        )

    def backup(
        self,
        *,
        to: Any,
        transport: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`backup`: the app's backup set, as `bmgr backupnow` makes it, by the manifest's rules, into
        the empty directory `to` (below)
          transport: cloud / d2d / reinstall
        """
        return self._send(
            "backup",
            {
                "to": to,
                "transport": transport,
            },
            device,
            timeout,
            check,
            args,
        )

    def clipboard(
        self,
        *,
        text: Any = None,
        label: Any = None,
        clear: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`clipboard`: the primary clip: sets it, or reads it back
        """
        return self._send(
            "clipboard",
            {
                "text": text,
                "label": label,
                "clear": clear,
            },
            device,
            timeout,
            check,
            args,
        )

    def alarms(
        self,
        *,
        fire: Any = None,
        exact: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`alarms`: the alarms set through every context, soonest first, with `inMs`; `fire` delivers
        one now; `exact` grants or revokes exact alarms (below)
          fire: an index, or `"next"`
          exact: bool
        """
        return self._send("alarms", {"fire": fire, "exact": exact}, device, timeout, check, args)

    def jobs(
        self,
        *,
        run: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`jobs`: the `JobScheduler` jobs pending and what each `waitingFor` (`latency`, `network`,
        `charging`, …); `run` starts one now
          run: a job id
        """
        return self._send("jobs", {"run": run}, device, timeout, check, args)

    def downloads(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`downloads`: the `DownloadManager` requests: `pending`, `running`, `successful` or `failed`,
        with destination and bytes
        """
        return self._send("downloads", {}, device, timeout, check, args)

    def pick(
        self,
        *,
        policy: Any = None,
        answer: Any = None,
        files: Any = None,
        path: Any = None,
        cancel: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`pick`: the documents, photo and camera pickers the app opened (below); without an answer,
        the policy and the requests waiting
          policy: ask / cancel
          answer: a request id, or `"next"`
        """
        return self._send(
            "pick",
            {
                "policy": policy,
                "answer": answer,
                "files": files,
                "path": path,
                "cancel": cancel,
            },
            device,
            timeout,
            check,
            args,
        )

    def share(
        self,
        *,
        policy: Any = None,
        answer: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`share`: the share sheet a phone draws when the app shares (below): answers it as a tap
        would, or sets whether shares draw it; without arguments, the policy and the sheet showing
          policy: sheet / handoff
          answer: `dismiss` / `copy` / a target's component, package or label
        """
        return self._send(
            "share",
            {
                "policy": policy,
                "answer": answer,
            },
            device,
            timeout,
            check,
            args,
        )

    def browser(
        self,
        *,
        answer: Any = None,
        url: Any = None,
        cancel: Any = None,
        start: Any = None,
        op: Any = None,
        tab: Any = None,
        selector: Any = None,
        value: Any = None,
        expression: Any = None,
        path: Any = None,
        timeout_ms: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`browser`: with `--browser script`, the pages open in the device's browser (below); `url`
        answers one with where the browser went, `cancel` closes it; without an answer, the mode and
        the open pages the device browser's open pages (`url`, `title`, `customTab`), and
        `available: false` with the `error` once its Chromium could not start; `start` starts it now
        rather than on the first link (`available` either way); `url` opens one, as a link from
        elsewhere does (below) answered by the CLI: the host Chromium's tabs (below); `state` (the
        default) lists `tabs` (`tab`, `url`, `title`, `opener`); `fill` types `value` into
        `selector`, `click` clicks it, `wait` waits for `selector` or for `url` in the tab's URL
        (`met`), `eval` returns the `value` of `expression`, `screenshot` writes a PNG to `path`
        (else base64 `png`). All but `state` and `open` act on `tab`, default the last opened still
        open
          answer: a page id, or `"next"`
          op: state / open / screenshot / fill / click / eval / wait / close
          timeout_ms: default 10000
        """
        return self._send(
            "browser",
            {
                "answer": answer,
                "url": url,
                "cancel": cancel,
                "start": start,
                "op": op,
                "tab": tab,
                "selector": selector,
                "value": value,
                "expression": expression,
                "path": path,
                "timeoutMs": timeout_ms,
            },
            device,
            timeout,
            check,
            args,
        )

    def webview(
        self,
        *,
        eval: Any = None,
        tab: Any = None,
        timeout_ms: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`webview`: the app's WebViews (below): `tabs` (`tab`, `url`, `title`, `progress`,
        `canGoBack`, `attached`, `shown`, `interfaces`), `available` and why not; with `eval`, the
        script's value in `tab` (else the newest on screen, else the newest) as `evaluateJavascript`
        reports it (`result`, JSON)
          timeout_ms: default 10000
        """
        return self._send(
            "webview",
            {
                "eval": eval,
                "tab": tab,
                "timeoutMs": timeout_ms,
            },
            device,
            timeout,
            check,
            args,
        )

    def assistant(
        self,
        *,
        invoke: Any = None,
        params: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`assistant`: the App Actions capabilities of the app's `shortcuts.xml`; `invoke` starts the
        activity the first fulfilling intent names, as Assistant does (below)
          invoke: a capability, e.g. `actions.intent.OPEN_APP_FEATURE`
          params: built-in intent parameter → value
        """
        return self._send(
            "assistant",
            {
                "invoke": invoke,
                "params": params,
            },
            device,
            timeout,
            check,
            args,
        )

    def appfunctions(
        self,
        *,
        execute: Any = None,
        params: Any = None,
        service: Any = None,
        describe: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`appfunctions`: the app's `AppFunctionService`s and function ids; `describe` adds each
        function's `metadata` (description, JSON Schemas of its parameters and result); `execute`
        calls one (`--sdk 36`), replying with its result document
          execute: a function id
          params: JSON
        """
        return self._send(
            "appfunctions",
            {
                "execute": execute,
                "params": params,
                "service": service,
                "describe": describe,
            },
            device,
            timeout,
            check,
            args,
        )

    def qualifiers(
        self,
        *,
        value: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`qualifiers`: a configuration change on the top activity; one that changes the display's
        size makes it a new display, as `display size` does: upright, with no preset and no fold
          value: e.g. `+night`, `+fr-rFR`
        """
        return self._send("qualifiers", {"value": value}, device, timeout, check, args)

    def data_layer(
        self,
        *,
        add_capability: Any = None,
        remove_capability: Any = None,
        oauth_response: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`dataLayer`: with `--pair`: this node, its peers and their capabilities, every data item,
        the open `ChannelClient` channels; adds or drops a capability of this node as if its
        `android_wear_capabilities` declared it; on the phone, `oauthResponse` answers the watch's
        open `RemoteAuthClient` request with that redirect URL
        """
        return self._send(
            "dataLayer",
            {
                "addCapability": add_capability,
                "removeCapability": remove_capability,
                "oauthResponse": oauth_response,
            },
            device,
            timeout,
            check,
            args,
        )

    def companion(
        self,
        *,
        policy: Any = None,
        answer: Any = None,
        request_id: Any = None,
        address: Any = None,
        disassociate: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`companion`: `CompanionDeviceManager`'s associations (each Data Layer peer is one, with a
        stable MAC; on the phone a watch has `DEVICE_PROFILE_WATCH`) and how `associate()` is
        answered: by policy (default `accept`, the first candidate: a peer, or a Bluetooth device in
        range that matches one of the request's device filters (address, name pattern, service
        UUIDs)), or with `ask` a `companion` event `{state: chooser, request}` that waits for
        `answer`. API 33+ answers `onAssociationCreated`; earlier APIs' chooser `IntentSender` is
        not driven, so `onFailure`
          policy: accept / reject / ask
          answer: accept / reject
          disassociate: an id
        """
        return self._send(
            "companion",
            {
                "policy": policy,
                "answer": answer,
                "requestId": request_id,
                "address": address,
                "disassociate": disassociate,
            },
            device,
            timeout,
            check,
            args,
        )

    def auth(
        self,
        *,
        action: Any = None,
        user_id: Any = None,
        email: Any = None,
        display_name: Any = None,
        given_name: Any = None,
        family_name: Any = None,
        id_token: Any = None,
        access_token: Any = None,
        server_auth_code: Any = None,
        scopes: Any = None,
        signed_in: Any = None,
        accounts: Any = None,
        add_account: Any = None,
        remove_account: Any = None,
        select_account: Any = None,
        app_signed_in: Any = None,
        picker: Any = None,
        phone_hint: Any = None,
        answer: Any = None,
        consent: Any = None,
        request_id: Any = None,
        error_code: Any = None,
        fido_available: Any = None,
        authorized: Any = None,
        server_client_ids: Any = None,
        sms_consent: Any = None,
        message: Any = None,
        full: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`auth`: the device's Google accounts, the current one of which One Tap, `GoogleSignIn`,
        `AuthorizationClient` and Credential Manager's Sign in with Google (above) hand the app, and
        `SmsRetriever` / FIDO; `authorized` makes the account a returning user for
        `filterByAuthorizedAccounts`, and `signOut` clears it. `appSignedIn` is whether the app has
        signed in with legacy `GoogleSignIn`, `picker` is its account picker's policy and `answer`
        answers a waiting picker. Without an action it sets the fields given; the ID token is
        rebuilt from the account unless `idToken` is given; `clear` returns to the launch state;
        `full` adds tokens and scopes to the reply
          action: signIn / signOut / appSignOut / addAccount / removeAccount / selectAccount / sms /
            clear
          app_signed_in: a boolean or an account's email
          picker: auto / ask / cancel
          phone_hint: pick / cancel
          answer: `account` / `continue` / `cancel` / a status
          server_client_ids: the registered web clients; `null` for any
          sms_consent: allow / deny
        """
        return self._send(
            "auth",
            {
                "action": action,
                "userId": user_id,
                "email": email,
                "displayName": display_name,
                "givenName": given_name,
                "familyName": family_name,
                "idToken": id_token,
                "accessToken": access_token,
                "serverAuthCode": server_auth_code,
                "scopes": scopes,
                "signedIn": signed_in,
                "accounts": accounts,
                "addAccount": add_account,
                "removeAccount": remove_account,
                "selectAccount": select_account,
                "appSignedIn": app_signed_in,
                "picker": picker,
                "phoneHint": phone_hint,
                "answer": answer,
                "consent": consent,
                "requestId": request_id,
                "errorCode": error_code,
                "fidoAvailable": fido_available,
                "authorized": authorized,
                "serverClientIds": server_client_ids,
                "smsConsent": sms_consent,
                "message": message,
                "full": full,
            },
            device,
            timeout,
            check,
            args,
        )

    def peer(
        self,
        *,
        name: Any,
        op: Any = None,
        command: Any = None,
        addresses: Any = None,
        address: Any = None,
        events: Any = None,
        dir: Any = None,
        env: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`peer`: a peer: a process playing a device, given its device's events and running the
        commands it sends; `start` replies its `pid`, `stop` ends it and what it started
          op: start / stop / status
          command: a list, or a string run by `sh -c`
        """
        return self._send(
            "peer",
            {
                "op": op,
                "name": name,
                "command": command,
                "addresses": addresses,
                "address": address,
                "events": events,
                "dir": dir,
                "env": env,
            },
            device,
            timeout,
            check,
            args,
        )

    def configure(
        self,
        *,
        state: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`configure`: applies each section of the document as the command it names, in order; replies
        `applied` and `skipped` (sections this device has no command for)
          state: a device state document
        """
        return self._send("configure", {"state": state}, device, timeout, check, args)

    def play_services(
        self,
        *,
        state: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`playServices`: Google Play services as availability checks report it (below); returns the
        state, status and version
          state: installed / none / outdated / disabled / invalid
        """
        return self._send("playServices", {"state": state}, device, timeout, check, args)

    def resize(
        self,
        *,
        width_dp: Any,
        height_dp: Any,
        density: Any = None,
        posture: Any = None,
        orientation: Any = None,
        hinge_dp: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`resize`: resizes the display, as dragging a resizable emulator or a desktop window does;
        the window has no fold unless `posture` gives it one
          density: `hdpi`, `420dpi`, or a number
        """
        return self._send(
            "resize",
            {
                "widthDp": width_dp,
                "heightDp": height_dp,
                "density": density,
                "posture": posture,
                "orientation": orientation,
                "hingeDp": hinge_dp,
            },
            device,
            timeout,
            check,
            args,
        )

    def device_(
        self,
        *,
        value: Any,
        density: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`device`: switches to a reference device's size and fold (a zero-width one, whatever hinge
        was set before), upright
          value: phone / foldable / foldable-folded / tablet / desktop
        """
        return self._send(
            "device",
            {
                "value": value,
                "density": density,
            },
            device,
            timeout,
            check,
            args,
        )

    def rotate(
        self,
        *,
        value: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`rotate`: turns the display; the fold turns with it. A phone also turns by itself for the
        top activity's fixed orientation (below)
          value: `0`/`90`/`180`/`270`, `portrait`, `landscape`; default a quarter turn
        """
        return self._send("rotate", {"value": value}, device, timeout, check, args)

    def posture(
        self,
        *,
        value: Any,
        orientation: Any = None,
        hinge_dp: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`posture`: the fold the app's `WindowInfoTracker` reports; on an open foldable its hinge
        follows (180° flat, 90° half-opened)
          value: none / flat / half-opened / book / tabletop
          orientation: vertical / horizontal
        """
        return self._send(
            "posture",
            {
                "value": value,
                "orientation": orientation,
                "hingeDp": hinge_dp,
            },
            device,
            timeout,
            check,
            args,
        )

    def fold(
        self,
        *,
        value: Any = None,
        angle: Any = None,
        duration_ms: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`fold`: turns a foldable's hinge (below), as a hand opens or closes it: below 30° the app is
        on the cover screen, from 30° the inner one, half-opened up to 150° and flat from there.
        Replies at once; `fold` events follow
          value: open / half / close
          angle: 0 shut to 180 flat
          duration_ms: 800 for a named `value`, else 0; at most 60000
        """
        return self._send(
            "fold",
            {
                "value": value,
                "angle": angle,
                "durationMs": duration_ms,
            },
            device,
            timeout,
            check,
            args,
        )

    def font_scale(
        self,
        *,
        value: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`fontScale`: the system font size, as a configuration change
        """
        return self._send("fontScale", {"value": value}, device, timeout, check, args)

    def display(
        self,
        *,
        size: Any = None,
        density: Any = None,
        cutout: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`display`: without arguments: size, density, orientation, rotation, font scale, night,
        locale, fold, cutout and qualifiers; with them, as `wm size` / `wm density`, or the display
        cutout an emulator cutout overlay gives it
          size: `"WxH"` px or `reset`
          density: dpi or `reset`
          cutout: none / punch-hole / tall / double / corner / waterfall
        """
        return self._send(
            "display",
            {
                "size": size,
                "density": density,
                "cutout": cutout,
            },
            device,
            timeout,
            check,
            args,
        )

    def displays(
        self,
        *,
        action: Any = None,
        display: Any = None,
        name: Any = None,
        type: Any = None,
        width_dp: Any = None,
        height_dp: Any = None,
        density: Any = None,
        qualifiers: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`displays`: the displays, and secondary ones plugged in, unplugged and resized; see More
        than one display
          action: list / add / remove / change
          type: external / virtual / rear
        """
        return self._send(
            "displays",
            {
                "action": action,
                "display": display,
                "name": name,
                "type": type,
                "widthDp": width_dp,
                "heightDp": height_dp,
                "density": density,
                "qualifiers": qualifiers,
            },
            device,
            timeout,
            check,
            args,
        )

    def battery(
        self,
        *,
        level: Any = None,
        plugged: Any = None,
        charging: Any = None,
        power_save: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`battery`: `BatteryManager`, the sticky `BATTERY_CHANGED`, and the power connected /
        disconnected, low / okay (at 15% / 20%, as `BatteryService` does) and power-save broadcasts
          plugged: ac / usb / wireless / none
        """
        return self._send(
            "battery",
            {
                "level": level,
                "plugged": plugged,
                "charging": charging,
                "powerSave": power_save,
            },
            device,
            timeout,
            check,
            args,
        )

    def location(
        self,
        *,
        place: Any = None,
        lat: Any = None,
        lng: Any = None,
        locality: Any = None,
        admin_area: Any = None,
        country: Any = None,
        country_code: Any = None,
        postal_code: Any = None,
        address: Any = None,
        accuracy: Any = None,
        altitude: Any = None,
        bearing: Any = None,
        speed: Any = None,
        route: Any = None,
        loop: Any = None,
        interval_ms: Any = None,
        meters_per_second: Any = None,
        op: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`location`: a fix from the platform's GPS, network and fused providers (and GMS fused
        location), shared across every context's `LocationManager`. Starts at Mountain View
        (matching the Android Emulator) unless `--location` (`COMPOSE_PREVIEW_SIMULATOR_LOCATION`,
        or `SIM_LOCATION` in `simulator-service`) sets another city, `lat,lng`, or `none`.
        `Geocoder` resolves built-in cities and custom places offline for both reverse and forward
        lookups. With `route`, plays a route back: a `.gpx`, `.kml` or `.geojson` file (absolute, or
        relative to the simulator's working directory; a `--state` file's or scenario's relative to
        that file) or a preset (`run`, `cycle`, `drive`) from the current fix, a fix every
        `intervalMs` (1000) of the simulator's clock, so `clock advance` steps through it; `speed`
        is then a multiplier. A `location` event reports each fix and each change of state; a fix of
        its own stops the route. See Location routes
          route: a `.gpx`, `.kml` or `.geojson` file, or `run` / `cycle` / `drive`
          meters_per_second: for a route file whose points carry no times (5)
          op: get / status / pause / resume / stop
        """
        return self._send(
            "location",
            {
                "place": place,
                "lat": lat,
                "lng": lng,
                "locality": locality,
                "adminArea": admin_area,
                "country": country,
                "countryCode": country_code,
                "postalCode": postal_code,
                "address": address,
                "accuracy": accuracy,
                "altitude": altitude,
                "bearing": bearing,
                "speed": speed,
                "route": route,
                "loop": loop,
                "intervalMs": interval_ms,
                "metersPerSecond": meters_per_second,
                "op": op,
            },
            device,
            timeout,
            check,
            args,
        )

    def controls(
        self,
        *,
        op: Any = None,
        panel: Any = None,
        key: Any = None,
        value: Any = None,
        values: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`controls`: lists the control panels (`location`, on a watch `whs`, and plugins') with their
        controls, values and whether the app is using each, or sets values within each control's
        range; see Control panels
          op: list / set
        """
        return self._send(
            "controls",
            {
                "op": op,
                "panel": panel,
                "key": key,
                "value": value,
                "values": values,
            },
            device,
            timeout,
            check,
            args,
        )

    def splash(
        self,
        *,
        op: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`splash`: the splash screen's state and its last launch's; `show` holds the resumed
        activity's splash up until `hide`; see Splash screen
          op: state / show / hide
        """
        return self._send("splash", {"op": op}, device, timeout, check, args)

    def timezone(
        self,
        *,
        value: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`timezone`: the default time zone, and `TIMEZONE_CHANGED`
          value: `Asia/Tokyo`
        """
        return self._send("timezone", {"value": value}, device, timeout, check, args)

    def screen(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`screen`: the screen on, in ambient or off: `isInteractive`, `Display.getState()`, the
        screen broadcasts, the app's ambient callbacks and the wrist-tilt gesture
        """
        return self._send("screen", {}, device, timeout, check, args)

    def ambient(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`ambient`: the screen on, in ambient or off: `isInteractive`, `Display.getState()`, the
        screen broadcasts, the app's ambient callbacks and the wrist-tilt gesture
        """
        return self._send("ambient", {}, device, timeout, check, args)

    def tilt(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`tilt`: the screen on, in ambient or off: `isInteractive`, `Display.getState()`, the screen
        broadcasts, the app's ambient callbacks and the wrist-tilt gesture
        """
        return self._send("tilt", {}, device, timeout, check, args)

    def wake(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`wake`: the screen on, in ambient or off: `isInteractive`, `Display.getState()`, the screen
        broadcasts, the app's ambient callbacks and the wrist-tilt gesture
        """
        return self._send("wake", {}, device, timeout, check, args)

    def palm(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`palm`: the screen on, in ambient or off: `isInteractive`, `Display.getState()`, the screen
        broadcasts, the app's ambient callbacks and the wrist-tilt gesture
        """
        return self._send("palm", {}, device, timeout, check, args)

    def sleep(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`sleep`: the screen on, in ambient or off: `isInteractive`, `Display.getState()`, the screen
        broadcasts, the app's ambient callbacks and the wrist-tilt gesture
        """
        return self._send("sleep", {}, device, timeout, check, args)

    def home(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`home`: with `--launcher`: the app goes to the background and the home screen shows; returns
        the grid and what is on it
        """
        return self._send("home", {}, device, timeout, check, args)

    def drawer(
        self,
        *,
        action: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`drawer`: the app drawer
          action: open / close
        """
        return self._send("drawer", {"action": action}, device, timeout, check, args)

    def shortcuts(
        self,
        *,
        action: Any = None,
        activity: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`shortcuts`: the app's static, dynamic and pinned shortcuts; `open` shows a launcher icon's
        long-press popup
          action: list / open
        """
        return self._send(
            "shortcuts",
            {
                "action": action,
                "activity": activity,
            },
            device,
            timeout,
            check,
            args,
        )

    def shortcut(
        self,
        *,
        shortcut_id: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`shortcut`: opens a shortcut, as tapping it in the popup does
        """
        return self._send("shortcut", {"shortcutId": shortcut_id}, device, timeout, check, args)

    def widgets(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`widgets`: the app's widget providers (sizes, spans, resize mode, configure, preview) and
        the widgets placed
        """
        return self._send("widgets", {}, device, timeout, check, args)

    def widget(
        self,
        *,
        action: Any = None,
        provider: Any = None,
        widget_id: Any = None,
        cell_x: Any = None,
        configure: Any = None,
        answer: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`widget`: places, removes, resizes and updates the app's widgets on the home screen; `pin`
        answers a `requestPinAppWidget` (`"answer":"accept"` / `"reject"`)
          action: add / remove / resize / update / reconfigure / pin
        """
        return self._send(
            "widget",
            {
                "action": action,
                "provider": provider,
                "widgetId": widget_id,
                "cellX": cell_x,
                "configure": configure,
                "answer": answer,
            },
            device,
            timeout,
            check,
            args,
        )

    def picker(
        self,
        *,
        action: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`picker`: the widget picker
          action: open / close
        """
        return self._send("picker", {"action": action}, device, timeout, check, args)

    def restart(
        self,
        *,
        keep_data: Any = None,
        settle: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`restart`: the app again in a fresh simulator JVM, its data kept; see Restart and update
          keep_data: default true
          settle: default true
        """
        return self._send(
            "restart",
            {
                "keepData": keep_data,
                "settle": settle,
            },
            device,
            timeout,
            check,
            args,
        )

    def update(
        self,
        *,
        apk: Any,
        keep_data: Any = None,
        settle: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`update`: another APK (a rebuild) in a fresh simulator JVM, as `adb install -r`
          keep_data: default true
          settle: default true
        """
        return self._send(
            "update",
            {
                "apk": apk,
                "keepData": keep_data,
                "settle": settle,
            },
            device,
            timeout,
            check,
            args,
        )

    def reload(
        self,
        *,
        full: Any = None,
        keep_data: Any = None,
        settle: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`reload`: with `--project`: compiles the edit and restarts the app on the changed classes;
        see Live reload
          keep_data: default true
          settle: default true
        """
        return self._send(
            "reload",
            {
                "full": full,
                "keepData": keep_data,
                "settle": settle,
            },
            device,
            timeout,
            check,
            args,
        )

    def restore(
        self,
        *,
        from_: Any = None,
        transport: Any = None,
        settle: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`restore`: the app on a new phone: a fresh simulator JVM started from a backup set, or from
        one taken now (below)
          from_: a `backup` set
          transport: `cloud`
          settle: default true
        """
        return self._send(
            "restore",
            {
                "from": from_,
                "transport": transport,
                "settle": settle,
            },
            device,
            timeout,
            check,
            args,
        )

    def snapshot_data(
        self,
        *,
        to: Any,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`snapshotData`: copies the app's data directory and external storage to `to/data` and
        `to/external` (what `restart` keeps), Play services' data for the app
        (`play-services.json`), its `AndroidKeyStore` keys (`keystore.json`), and its runtime
        permissions (`permissions.json`: the grants, the policy, the per-permission answers and the
        dialog denials), which a restarted or updated app keeps as `adb install -r` does
        """
        return self._send("snapshotData", {"to": to}, device, timeout, check, args)

    def snapshot(
        self,
        *,
        save: Any = None,
        overwrite: Any = None,
        list: Any = None,
        all: Any = None,
        delete: Any = None,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`snapshot`: named full-state snapshots: `save` keeps what `snapshotData` copies (data,
        external storage, Play services data, permissions, app settings) under a name, per package,
        with the app's versionCode and the launch's `--state` document; `overwrite` replaces one of
        that name. `list` (the default; `all` for every package) and `delete`. `launch
        --from-snapshot <name>` starts from one, before `Application.onCreate()`, warning when it
        was saved by another versionCode
        """
        return self._send(
            "snapshot",
            {
                "save": save,
                "overwrite": overwrite,
                "list": list,
                "all": all,
                "delete": delete,
            },
            device,
            timeout,
            check,
            args,
        )

    def quit(
        self,
        *,
        device: str | None = None,
        timeout: float = 120,
        check: bool = True,
        **args: Any,
    ) -> Any:
        """`quit`: exits
        """
        return self._send("quit", {}, device, timeout, check, args)
