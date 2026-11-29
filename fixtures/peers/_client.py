"""Makes `android_simulator` importable for the peers here: the installed package, else this
repository's `clients/python`."""

import os
import sys

try:
    import android_simulator  # noqa: F401
except ImportError:
    sys.path.insert(
        0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "clients", "python")
    )
