# Redraw sample

A list of conferences; tapping one opens its sessions under a **Bookmarked Sessions** header. The
header first draws as plain text with a spinner, while a design for it loads in the background
(about 0.9 s of real file I/O and sleep on `Dispatchers.IO`, in a `redraw:load-design` trace
section). Then a taller, coloured header with the test tag `livery:section:bookmarks` replaces it.
While it loads, every other frame takes 40 ms of the main thread, as a heavy first composition does.

The load races `withTimeoutOrNull(1_000)` on `Dispatchers.Main`, as a ViewModel's scope would run
it, and logs which won, with the time on both clocks:

```
RedrawSample: design loaded after 931ms wall, 923ms uptime
```

On a device the load wins. A main looper clock that runs ahead of real time makes the timeout win
instead (`design timed out after 928ms wall, 1515ms uptime`).

```sh
./gradlew :samples:redraw:assembleDebug :simulator-cli:installDist
S=simulator/cli/build/install/android-simulator/bin/android-simulator
$S start samples/redraw/build/outputs/apk/debug/redraw-debug.apk
$S cmd tap --text "droidcon London 2026"
$S cmd '{"cmd":"wait","ms":3000}'
$S logs | grep RedrawSample
$S stop
```
