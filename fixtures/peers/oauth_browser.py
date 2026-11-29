#!/usr/bin/env python3
"""The person at an OAuth sign-in page, as a simulator peer, for `--browser script`: each page the
app opens in the browser (a Custom Tab, AppAuth's authorization request) is answered with where
the browser would go next.

    peer:
      - { name: oauth, command: [python3, peers/oauth_browser.py], events: [browser] }

For an authorization-code request (`response_type=code` with a `redirect_uri`):

- **A server it can sign in to** answers with a real code. Home Assistant is one: its
  `/auth/authorize` page is signed in through HA's own login flow API (`/auth/login_flow`, with the
  request's `client_id`, `redirect_uri` and PKCE `code_challenge`), as its login page would, so
  the app's token exchange gets real tokens. The device's `10.0.2.2` is this machine.
- **Any other server** (Google's consent screen, say) is declined: the redirect carries
  `error=access_denied` and the request's `state`, as when the person taps Cancel on the consent
  page. No code is made up.

A page that isn't an authorization request is closed with nothing handed back (backing out of the
browser). $OAUTH_ANSWER changes that: `login` (the default, above), `deny` (decline every
request), `cancel` (back out of every page) or `none` (answer nothing: the test does). The
account is $OAUTH_USERNAME / $OAUTH_PASSWORD, else $HA_USERNAME / $HA_PASSWORD, else `test` /
`test` (fixtures/home-assistant's owner).
"""

import json
import os
import threading
import urllib.error
import urllib.parse
import urllib.request

import _client  # puts android_simulator on the path
from android_simulator import Simulator

ANSWER = os.environ.get("OAUTH_ANSWER", "login")
USERNAME = os.environ.get("OAUTH_USERNAME", os.environ.get("HA_USERNAME", "test"))
PASSWORD = os.environ.get("OAUTH_PASSWORD", os.environ.get("HA_PASSWORD", "test"))
HOST_ALIASES = {"10.0.2.2": "127.0.0.1"}


def with_query(uri: str, **params: str) -> str:
    """[uri] with [params] added to its query, as an authorization server builds a redirect."""
    parts = urllib.parse.urlsplit(uri)
    query = urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
    query += [(k, v) for k, v in params.items() if v is not None]
    return urllib.parse.urlunsplit(parts._replace(query=urllib.parse.urlencode(query)))


def host_base(url: str) -> str:
    """The server's base URL as this machine reaches it."""
    parts = urllib.parse.urlsplit(url)
    host = HOST_ALIASES.get(parts.hostname or "", parts.hostname or "")
    netloc = host + (f":{parts.port}" if parts.port else "")
    return urllib.parse.urlunsplit((parts.scheme, netloc, "", "", ""))


def post_json(url: str, body: dict) -> dict:
    request = urllib.request.Request(
        url, data=json.dumps(body).encode(), headers={"Content-Type": "application/json"}
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.loads(response.read().decode() or "{}")


def home_assistant_code(url: str, params: dict) -> str | None:
    """A code from Home Assistant's login flow for the request at [url], or None if it isn't one."""
    if urllib.parse.urlsplit(url).path.rstrip("/") != "/auth/authorize":
        return None
    base = host_base(url)
    try:
        with urllib.request.urlopen(base + "/auth/providers", timeout=10) as response:
            json.loads(response.read().decode())
    except (urllib.error.URLError, ValueError, OSError):
        return None
    flow_request = {
        "client_id": params["client_id"],
        "handler": ["homeassistant", None],
        "redirect_uri": params["redirect_uri"],
    }
    for key in ("code_challenge", "code_challenge_method"):
        if key in params:
            flow_request[key] = params[key]
    try:
        flow = post_json(base + "/auth/login_flow", flow_request)
        result = post_json(
            f"{base}/auth/login_flow/{flow['flow_id']}",
            {"client_id": params["client_id"], "username": USERNAME, "password": PASSWORD},
        )
    except urllib.error.HTTPError as e:
        print(f"Home Assistant refused the sign-in: {e.code} {e.read().decode(errors='replace')}")
        return None
    if result.get("type") != "create_entry":
        print(f"Home Assistant did not sign in: {result.get('errors') or result}")
        return None
    return result["result"]


def outcome(url: str) -> dict:
    """The `browser` command's arguments answering the page at [url]."""
    if ANSWER == "cancel":
        return {"cancel": True}
    params = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(url).query))
    redirect = params.get("redirect_uri")
    if params.get("response_type") != "code" or not redirect:
        return {"cancel": True}
    state = params.get("state")
    if ANSWER == "login":
        code = home_assistant_code(url, params)
        if code is not None:
            print(f"signed in to {host_base(url)} as {USERNAME}")
            return {"url": with_query(redirect, code=code, state=state)}
    print(f"declined the authorization request to {host_base(url)}")
    return {"url": with_query(redirect, error="access_denied", state=state)}


def answer(sim: Simulator, event: dict) -> None:
    url = event.get("url") or ""
    print(f"page {event.get('id')}: {url}")
    try:
        sim.cmd("browser", answer=event.get("id"), **outcome(url))
    except Exception as e:
        print(f"answering page {event.get('id')} failed: {e}")


def attach(sim: Simulator) -> None:
    """Answers each page the app opens, those it opened while this peer was starting included."""
    if ANSWER == "none":
        return
    _client.on_every(
        sim,
        lambda e: e.get("event") == "browser" and e.get("op") == "open" and e.get("waiting"),
        # Off the event thread: the sign-in calls a server, and the reply arrives on the reader.
        lambda e: threading.Thread(target=answer, args=(sim, e), daemon=True).start(),
    )


if __name__ == "__main__":
    sim = Simulator.peer()
    attach(sim)
    sim.serve()
