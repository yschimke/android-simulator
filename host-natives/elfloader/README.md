# ELF loader

`libelfloader` maps and links an APK's own Android libraries inside the simulator's JVM. What it is
for and how a launch uses it:
[`docs/design/SIMULATOR_NATIVE_LIBRARIES.md`](../../docs/design/SIMULATOR_NATIVE_LIBRARIES.md#the-elf-loader).

It is [apksim](https://github.com/aglose/apksim)'s (Apache-2.0, `upstream/LICENSE`):

- `upstream/` holds unmodified copies of its `native/` files, and
  `simulator/aglose-apksim/src/main/java/dev/apksim/` those of its Java side.
  [`sources.sha256`](sources.sha256) records the commit and each file; `host-natives/test_elfloader.py`
  fails on a copy that differs.
- `simulator.c` is ours: it stands in for the files left out below, and answers which imports the
  loader has nothing for. So are `dlopen.c`, which includes `bionic_common.c` with its `elf_load`
  renamed, so that native code's `dlopen` asks the same, and its `bionic_lookup`, so that Go's
  runtime finds a thread-local slot that is free; `resolve.c`, which includes `elfloader.c` with
  its `bionic_lookup` renamed, for `_Unwind_Resume`; and `onload.c`, which includes the JNI
  bridge with its `elf_find` renamed, so that a library whose `JNI_OnLoad` fails does not load.
- `linux.c` is ours too: signals a garbage collector uses, the unwinder and the few other functions
  of Android's libc that upstream's shim for Linux lacks. `signals.c` includes `bionic_signals.c`
  with its lock made safe for the handlers that `linux.c` lets run.
- The Java classes that the copies call but that are not copies are stand-ins of ours, listed in
  [`simulator/aglose-apksim/NOTICE`](../../simulator/aglose-apksim/NOTICE).
- `build.sh <out>` builds it for the machine it runs on: macOS arm64 or Linux x86_64.
  `compat.h` has what a glibc older than 2.38 lacks, and the `stderr` the loader logs to on Linux.
- `.github/workflows/elfloader.yml` publishes both builds as the release `tag.sh` names, a hash of
  the sources, whenever they change on `main`.
- Builds download the release that `gradle/libs.versions.toml` pins (`elfloader` and the two
  hashes). While the sources differ from it, they compile the loader for their own machine, and a
  release of android-simulator fails: after a change here lands and `elfloader.yml` has published
  it, bump the pin. `-Pandroid-simulator.elfLoader=build` always compiles, and `none` leaves it out.

To take a newer apksim, run `sync.sh <apksim checkout> [<commit>]`, then build and run
`./gradlew :simulator-host:test --tests '*ElfLibrariesTest'`.

## Left out

| Upstream file | What it does | Here |
| --- | --- | --- |
| `nativegl.c`, `NativeWindows` | native EGL and `ANativeWindow_*` on ANGLE (macOS) | not served on a Mac; on Linux, `host-natives/bionic`'s |
| `aaudio.c` | AAudio over AudioToolbox (macOS) | the same |
| `devicepaths.c`, `DevicePaths` | `/system/fonts`, `/proc`, `/sys` and `/sdcard` as a device has them | the host's |
| `linux/rawslot.c` | libraries that make their own system calls, on arm64 Linux | no build for that host |

`assets.c`, `alooper.c`, `jnigraphics.c` and `atrace.c` are built, as the copied files call them.
Tracing is always off.
