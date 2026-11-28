# Desk clock face

An androidx watch face for the simulator's desk clock (`android-simulator open <apk>`, see
[docs/SIMULATOR.md, "A watch face on the desk"](../../docs/SIMULATOR.md#a-watch-face-on-the-desk)):

| Part | Exercises |
| --- | --- |
| `DeskClockService` | a watch face service, which `open` detects; hour and minute hands and a second hand that ticks once a second; in ambient only the hands, on black |
| Style | an accent colour (Amber, Teal, Rose: the ring and second hand) and the hour ticks on or off, for the desk clock's Style menu |
| Left and right slots | no default source: the desk clock fills them with the desktop's weather and sunrise / sunset (or battery), and its right-click menu chooses others |
| `TapCounterSource` | the face's own complication data source, bound to its slot by the desk clock; its tap action is a broadcast that counts taps (`DeskClockSample: tap <n>`) and asks for the complication again, so a click shows on the face |

A watch face service, not a Watch Face Format face, because `open` reads both and the simulator
hosts a service face with nothing else installed; Google is moving faces to Watch Face Format,
which the simulator runs through the Declarative Watch Face runtime or its own compiler
(`--dwf-runtime`). It is small on purpose: a frame a second, so what the desk clock costs awake and in ambient is the
simulator's and the shell's, not the face's.

```
./gradlew :simulator-cli:installDist :samples:watchface:assembleDebug
simulator/cli/build/install/android-simulator/bin/android-simulator open \
    samples/watchface/build/outputs/apk/debug/watchface-debug.apk
```

## The usability check

[`usability/`](usability) drives the desk clock with real desktop input (`java.awt.Robot` on the
same display): a click on the complication, the wheel, a drag, the pointer leaving (ambient) and
coming back (awake), the menu's "Ambient now" and a click in ambient, then a relaunch (the window
comes back where it was) and `--still`. It measures the simulator's and the shell's CPU awake and
in ambient, and uses the control channel only to find the window and to read events.

```
./gradlew :simulator-cli:installDist :samples:watchface:assembleDebug
xvfb-run -a -s "-screen 0 1280x800x24" samples/watchface/usability/run.sh
```

On Linux under Xvfb, 2026-11-28:

```
click.complication: tapped true, the face shows '1 taps' 813 ms after the click
wheel: 240 -> 319 pt, window now at 966,38
drag: from 966,38 to 816,118; taps fired: 0
cpu.awake: simulator 14.6%, shell 1.8% of one core over 20 s
idle.ambient: ambient 5798 ms after the pointer left (--ambient-after 6)
cpu.ambient: simulator 1.4%, shell 1.1% of one core over 30 s
hover.wakes: on 7 ms after the pointer came over the face
menu.ambientNow: screen ambient with the pointer still over the face
click.inAmbient: woke the watch; taps fired: 0 (a first touch in ambient only wakes)
relaunch: the window at 816,118, 319 pt across
still: 200x200, corner alpha 0, written 3 times, last rewritten 9968 ms after the first, in 6 ms
```

The awake figure includes the JIT still settling in the first minute; a longer run settles near
8%.
