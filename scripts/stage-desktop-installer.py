"""Names the CLI's jpackage installer for a release: android-simulator-<version>-<platform>.<ext>.

Run from the repository root after `./gradlew :simulator-cli:packageInstaller`, with PLATFORM
(linux-x64, windows-x64, macos-x64, macos-arm64), FORMAT (deb, msi, dmg) and, for a release,
RELEASE_TAG (v1.2.3) set. Copies the one installer jpackage wrote into _desktop-release/ beside a
SHA256SUMS-<platform> file in `sha256sum` format, which `sha256sum -c` checks.
"""

import hashlib
import os
from pathlib import Path
import shutil


def main() -> None:
    platform = os.environ["PLATFORM"]
    fmt = os.environ["FORMAT"]
    tag = os.environ.get("RELEASE_TAG", "")
    built = sorted(Path("simulator/cli/build/jpackage/out").glob(f"*.{fmt}"))
    if len(built) != 1:
        raise SystemExit(f"expected one .{fmt} installer, found {built}")
    version = tag.removeprefix("v") if tag else "ci"
    staging = Path("_desktop-release")
    staging.mkdir(exist_ok=True)
    target = staging / f"android-simulator-{version}-{platform}.{fmt}"
    shutil.copy2(built[0], target)
    digest = hashlib.sha256()
    with target.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    (staging / f"SHA256SUMS-{platform}").write_text(f"{digest.hexdigest()}  {target.name}\n")
    print(target)


if __name__ == "__main__":
    main()
