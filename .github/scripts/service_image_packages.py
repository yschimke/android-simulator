#!/usr/bin/env python3
"""The arguments of `apt-get install` that a service image is built with, for service-images.yml.

    service_image_packages.py guest|compose
"""

import re
import sys
from pathlib import Path

SERVICE = Path(__file__).resolve().parents[2] / "simulator/service"


def guest():
    lists = re.findall(r"^packages\+?=\((.*)\)$", (SERVICE / "guest/build-image.sh").read_text(), re.M)
    return " ".join(lists)


def compose():
    image = (SERVICE / "compose/Dockerfile").read_text().split("\nFROM ")[-1].replace("\\\n", " ")
    return re.search(r"apt-get install -y (.*?) &&", image)[1]


if __name__ == "__main__":
    words = {"guest": guest, "compose": compose}[sys.argv[1]]().split()
    if "libwebkit2gtk-4.1-0" not in words:
        sys.exit(f"no WebKitGTK among {words}: has the {sys.argv[1]} image's list moved?")
    print(" ".join(words))
