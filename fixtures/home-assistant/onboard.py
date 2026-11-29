#!/usr/bin/env python3
"""Onboards a fresh Home Assistant through its own REST API, as its first-run screens would: the
owner, then `core_config` and `analytics`. Standard library only.

    onboard.py [--url http://127.0.0.1:8123]

The owner is $HA_USERNAME / $HA_PASSWORD (default `test` / `test`). An instance already onboarded
is left as it is. With $HA_TOKEN_FILE set, the owner's tokens are written there as JSON
(`access_token`, `refresh_token`), for a test that calls the API itself.
"""

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request


def call(url, path, body=None, form=None, token=None):
    headers = {}
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    elif form is not None:
        data = urllib.parse.urlencode(form).encode()
        headers["Content-Type"] = "application/x-www-form-urlencoded"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    request = urllib.request.Request(url + path, data=data, headers=headers)
    with urllib.request.urlopen(request, timeout=60) as response:
        text = response.read().decode() or "null"
    return json.loads(text)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default=os.environ.get("HA_URL", "http://127.0.0.1:8123"))
    url = parser.parse_args().url.rstrip("/")
    username = os.environ.get("HA_USERNAME", "test")
    password = os.environ.get("HA_PASSWORD", "test")

    steps = {step["step"]: step["done"] for step in call(url, "/api/onboarding")}
    if steps.get("user"):
        print(f"{url} is already onboarded")
        return
    client_id = url + "/"
    created = call(
        url,
        "/api/onboarding/users",
        body={
            "client_id": client_id,
            "name": "Test Owner",
            "username": username,
            "password": password,
            "language": "en",
        },
    )
    tokens = call(
        url,
        "/auth/token",
        form={"client_id": client_id, "code": created["auth_code"], "grant_type": "authorization_code"},
    )
    access = tokens["access_token"]
    call(url, "/api/onboarding/core_config", body={}, token=access)
    call(url, "/api/onboarding/analytics", body={}, token=access)
    token_file = os.environ.get("HA_TOKEN_FILE")
    if token_file:
        with open(token_file, "w") as f:
            json.dump({k: tokens[k] for k in ("access_token", "refresh_token")}, f)
    print(f"onboarded {url}: owner {username}")


if __name__ == "__main__":
    try:
        main()
    except urllib.error.HTTPError as e:
        sys.exit(f"onboarding failed: {e.code} {e.read().decode(errors='replace')}")
