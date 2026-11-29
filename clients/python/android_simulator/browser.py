"""The app's browser, in whichever `--browser` mode the run has (docs/SIMULATOR.md, "The browser").

    browser = sim.browser()
    if not browser.available():
        raise unittest.SkipTest(browser.reason)
    m = sim.mark()
    sim.tap("Connect")
    page = browser.wait_open(since=m)        # the `browser` event, `op: open`
    if browser.mode == "script":
        browser.answer("rcha://auth-callback?code=abc&state=" + state_of(page["url"]))
    else:                                    # `device` (on the device's screen) or `host`
        browser.fill("#username", "restore")
        browser.fill("#password", "secret")
        browser.click("text=Log in")
    browser.wait_return(since=m)

- `script`: no page loads; the test answers the open page with the URL the browser went to last
  ([answer]) or backs out of it ([cancel]).
- `host`: the page is a tab of the host's Chromium, which the CLI drives: [fill], [click], [wait],
  [eval] and [screenshot] are the CLI's `browser` command, with its selectors.
- `device`: the page is on the device's own screen, its fields and links nodes of the hierarchy
  (the element's `id` is the node's `resourceId`, its label the `desc`), so [fill] and [click] tap
  and type there. `#id` and `text=Label` select alike in both modes; any other selector is a CSS
  selector in `host` and a label in `device`.
- `none`: links are `handoff` events; nothing opens.
"""

from __future__ import annotations

import time
from typing import Any

from .simulator import Event, Simulator, SimulatorError

#: The `--browser` modes.
MODES = ("device", "script", "host", "none")


class Browser:
    """The browser of [sim]'s device (or of [device] in a paired or multi-app run)."""

    def __init__(self, sim: Simulator, device: str | None = None) -> None:
        self.sim = sim
        self.device = device
        #: Why no browser is available, once [available] found none.
        self.reason: str | None = None

    # -- what there is ----------------------------------------------------------------------------

    def state(self) -> dict:
        """The `browser` command's answer: the `mode`, and the open `pages` (`device`), `pending`
        ones (`script`) or `tabs` (`host`). Without a browser (`none`), `{"mode": "none",
        "available": False, "error": …}`."""
        reply = self.sim.cmd("browser", check=False, **self._where())
        if isinstance(reply, dict) and reply.get("ok") is False:
            return {"mode": "none", "available": False, "error": reply.get("error")}
        return reply

    @property
    def mode(self) -> str:
        """`device`, `script`, `host` or `none`."""
        return self.state().get("mode") or "none"

    def available(self, start: bool = False) -> bool:
        """Whether a link opens a page: false for `none`, and for `device` or `host` once Chromium
        could not start (a `browser` event `op: error`, or `available: false`). In `device` mode
        [start] starts its Chromium now rather than on the first link, so a test learns before it
        taps whether there is one. [reason] says why there is none."""
        args = {"start": True} if start else {}
        reply = self.sim.cmd("browser", check=False, **args, **self._where())
        if isinstance(reply, dict) and reply.get("ok") is False:
            self.reason = reply.get("error") or "no browser"
            return False
        if reply.get("available") is False:
            self.reason = reply.get("error") or "the browser has no engine"
            return False
        failed = [
            e for e in self.sim.events
            if e.get("event") == "browser" and e.get("op") == "error" and self._mine(e)
        ]
        if failed and reply.get("mode") == "host":
            self.reason = failed[-1].get("error") or "the host browser did not start"
            return False
        return True

    # -- events -----------------------------------------------------------------------------------

    def wait_open(self, *, since: int = 0, timeout: float = 30, **fields: Any) -> Event:
        """The `browser` event `op: open` at or after [since]: the page's `url`, and its `id`
        (`script`), `tab` (`host`) or `customTab` and `intent` (`device`, `script`)."""
        return self._wait("open", since, timeout, fields)

    def wait_navigate(
        self, url_contains: str, *, since: int = 0, timeout: float = 30
    ) -> Event:
        """The first `navigate` event at or after [since] whose `url` contains [url_contains]
        (`device`, `host`)."""
        return self.sim.wait_event(
            lambda e: self._is("navigate", e) and url_contains in (e.get("url") or ""),
            since=since,
            timeout=timeout,
        )

    def wait_return(self, *, since: int = 0, timeout: float = 30, **fields: Any) -> Event:
        """The `return` event at or after [since]: the page handed the device a URL (`to`), an
        OAuth redirect to the app among them."""
        return self._wait("return", since, timeout, fields)

    def wait_closed(self, *, since: int = 0, timeout: float = 30, **fields: Any) -> Event:
        return self._wait("closed", since, timeout, fields)

    # -- script mode ------------------------------------------------------------------------------

    def answer(self, url: str, page: int | None = None) -> dict:
        """`script`: the browser went to [url] last; it closes and starts [url] as a browser starts
        a link it does not load (an OAuth redirect to the app's scheme). [page] is the open page's
        `id`, else the oldest."""
        return self.sim.cmd("browser", url=url, **self._page(page), **self._where())

    def cancel(self, page: int | None = None) -> dict:
        """`script`: backs out of the page with nothing handed back."""
        return self.sim.cmd("browser", cancel=True, **self._page(page), **self._where())

    # -- the page: host and device ----------------------------------------------------------------

    def fill(
        self, selector: str, value: str, *, tab: int | None = None, timeout: float = 10
    ) -> Any:
        """Types [value] into the field [selector] picks, replacing what it held."""
        if self.mode == "host":
            return self._host("fill", tab, selector=selector, value=value, timeoutMs=_ms(timeout))
        self._device_find(selector, timeout)
        self.sim.tap(**self._device_target(selector), settle=False, device=self.device)
        reply = self.sim.type_text(value, replace=True, device=self.device)
        self.sim.wait_still(1500, device=self.device)
        return reply

    def click(self, selector: str, *, tab: int | None = None, timeout: float = 10) -> Any:
        """Clicks the element [selector] picks (a link, a button)."""
        if self.mode == "host":
            return self._host("click", tab, selector=selector, timeoutMs=_ms(timeout))
        self._device_find(selector, timeout)
        return self.sim.tap(**self._device_target(selector), device=self.device)

    def wait(
        self,
        selector: str | None = None,
        *,
        url: str | None = None,
        tab: int | None = None,
        timeout: float = 10,
    ) -> bool:
        """Waits for [selector] to be on the page, or for [url] to be in the page's URL; whether it
        happened in [timeout] seconds."""
        if selector is None and url is None:
            raise ValueError("wait takes a selector or a url")
        if self.mode == "host":
            args = {"timeoutMs": _ms(timeout)}
            if selector is not None:
                args["selector"] = selector
            if url is not None:
                args["url"] = url
            return bool(self._host("wait", tab, **args).get("met"))
        deadline = time.time() + timeout
        while True:
            if url is not None:
                met = any(url in (p.get("url") or "") for p in self.state().get("pages") or [])
            else:
                met = bool(self.sim.find(**self._device_target(selector), device=self.device))
            if met:
                return True
            if time.time() > deadline:
                return False
            self.sim.cmd("wait", ms=500, **self._where())

    def eval(self, expression: str, *, tab: int | None = None) -> Any:
        """`host`: [expression]'s value in the page (a promise awaited)."""
        return self._host("eval", tab, expression=expression).get("value")

    def screenshot(self, path: str, *, tab: int | None = None) -> Any:
        """A PNG of the page: the tab's (`host`) or the device's screen showing it."""
        if self.mode == "host":
            return self._host("screenshot", tab, path=path)
        return self.sim.screenshot(path, device=self.device)

    def close(self, *, tab: int | None = None) -> Any:
        """Closes the page without handing back, as backing out of it does: the tab (`host`), the
        open page (`script`) or the browser screen (`device`, Back until it goes)."""
        mode = self.mode
        if mode == "host":
            return self._host("close", tab)
        if mode == "script":
            return self.cancel()
        for _ in range(10):
            if not self.state().get("pages"):
                return {}
            self.sim.back(device=self.device)
        raise SimulatorError("the device's browser did not close")

    # -- plumbing ---------------------------------------------------------------------------------

    def _where(self) -> dict:
        return {"device": self.device} if self.device else {}

    @staticmethod
    def _page(page: int | None) -> dict:
        return {} if page is None else {"answer": page}

    def _host(self, op: str, tab: int | None, **args: Any) -> dict:
        if tab is not None:
            args["tab"] = tab
        return self.sim.cmd("browser", op=op, **args, **self._where())

    @staticmethod
    def _device_target(selector: str) -> dict:
        """A page selector as the device's hierarchy finds it: `#id` is the node's `resourceId`,
        `text=Label` (or anything else) a label."""
        if selector.startswith("#"):
            return {"resourceId": selector[1:]}
        if selector.startswith("text="):
            return {"label": selector[len("text="):]}
        return {"label": selector}

    def _device_find(self, selector: str, timeout: float) -> None:
        target = self._device_target(selector)
        label = target.pop("label", None)
        self.sim.wait_for(label, timeout=timeout, device=self.device, **target)

    def _mine(self, event: Event) -> bool:
        return self.device is None or event.get("device") in (None, self.device)

    def _is(self, op: str, event: Event) -> bool:
        return event.get("event") == "browser" and event.get("op") == op and self._mine(event)

    def _wait(self, op: str, since: int, timeout: float, fields: dict) -> Event:
        return self.sim.wait_event(
            lambda e: self._is(op, e) and all(e.get(k) == v for k, v in fields.items()),
            since=since,
            timeout=timeout,
        )


def _ms(seconds: float) -> int:
    return int(seconds * 1000)
