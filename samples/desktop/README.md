# Desktop check app

A phone app for the simulator's desktop mode (`android-simulator --desktop`). Each row is one thing
the desktop shell brokers between an Android app and the host it runs on:

| Row | Exercises |
| --- | --- |
| Launches | a counter in `SharedPreferences`: it keeps counting only if the app's data survives a relaunch |
| Window | the display's size in dp and its width class: compact stacks the rows, wider puts the list beside them |
| Open website, Email | `ACTION_VIEW` of an `https` link and `ACTION_SENDTO` of a `mailto:` |
| Share text | `ACTION_SEND` through the chooser |
| Open file, Save file | `OpenDocument` and `CreateDocument`, reading and writing the document |
| Text field, Copy, Paste | typing, the Ctrl shortcuts, and the clipboard both ways |
| Probe the host | what a hostile app would try: read a canary in `~`, write there, fetch a page, open a raw socket past the proxy, run a host program; each `ok` or `blocked` (the sandbox's check) |
| Spinner | always animating, so a frame-rate measurement has frames |
| Row 0 … 99 | a list for the mouse wheel |

Every action also logs a `DesktopSample:` line.

Run it as a desktop app:

```
./gradlew :simulator-cli:installDist :samples:desktop:assembleDebug
simulator/cli/build/install/android-simulator/bin/android-simulator --desktop \
    samples/desktop/build/outputs/apk/debug/desktop-debug.apk
```

Or install it, so it has a launcher with its icon (`res/mipmap-anydpi-v26/ic_launcher.xml`) in the
desktop's menu, and run it from there:

```
simulator/cli/build/install/android-simulator/bin/android-simulator desktop install \
    samples/desktop/build/outputs/apk/debug/desktop-debug.apk
```

## The usability check

[`usability/`](usability) drives the app in its window with real desktop input (`java.awt.Robot` on
the same display): it clicks, types, scrolls, answers the file dialogs, checks the clipboard both
ways, resizes the window, closes it and launches the app again. It uses the control channel only to
find where things are (`find`) and to read the window's frame stats, and times each input to the
moment its pixels change on the screen. It needs JDK 21 for the simulator and a display; on a
machine without one, Xvfb:

```
COMPOSE_PREVIEW_SIMULATOR_JAVA=/path/to/jdk-21 \
  xvfb-run -a -s "-screen 0 1400x900x24" samples/desktop/usability/run.sh build/desktop-usability
```

On Linux the app runs on apksim; `ANDROID_SIMULATOR_BACKEND=robolectric` runs the same check on the simulator.

It prints a line per check (also in `results.txt`) and keeps a screenshot of each step. The app's
links go to a stand-in `xdg-open` that logs them (`opener.log`), and its data to a fresh profile.
The results from its first runs are in
[`docs/design/SIMULATOR_DESKTOP.md`](../../docs/design/SIMULATOR_DESKTOP.md#phase-1-results).
