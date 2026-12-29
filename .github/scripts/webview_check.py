#!/usr/bin/env python3
"""A WebView's page on apksim, with the packages this machine has.

    webview_check.py --cli CLI --apk APK [--log FILE]

APK is samples/desktop's. The page's text, its script's call into the app, a tap on its button and an H.264 clip.
"""

import argparse
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "clients", "python"))

from android_simulator import Simulator  # noqa: E402

PAGE = "ee.schimke.composeai.samples.desktop/.PageActivity"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cli", required=True)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--log", default="webview-check.log")
    args = parser.parse_args()
    with Simulator([args.apk], cli=[args.cli], args=["--headless"], log=args.log) as sim:
        assert sim.info()["backend"] == "aglose", sim.info()
        sim.cmd("startActivity", intent={"component": PAGE})
        for text in ("A page in a WebView", "Script says THREE", "Video 64x48"):
            sim.wait_for(text, timeout=30)
            print(f"ok   {text}", flush=True)
        sim.tap("Press")
        sim.wait_for("Pressed", timeout=30)
        print("ok   a tap", flush=True)


if __name__ == "__main__":
    main()
