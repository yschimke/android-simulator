# Prototypes: ten unusual ways to use the simulator

Ten ideas for what a JVM-hosted Android device can do that an emulator makes hard. Most of them
already exist. The rest are prototyped here as short scripts on the Python client: no new runtime
code, and each is a starting point, not a finished feature.

| # | Idea | Status | Where |
| --- | --- | --- | --- |
| 1 | A watch face as a desk clock, screensaver or desktop widget | **exists** | `android-simulator open face.apk [--tray] [--screensaver] [--still out.png]` ([docs](../../../docs/SIMULATOR.md#a-watch-face-on-the-desk)) |
| 2 | An agent playing the paired phone, fuzzing the Data Layer | peer **exists**; fuzzer is a prototype | `--data-layer agent` ([docs](../../../docs/SIMULATOR.md#the-agent-as-the-peer)); [`datalayer_fuzz.py`](datalayer_fuzz.py) |
| 3 | One app on phone, watch, car, glasses and XR at once | pairs and glasses **exist**; all form factors side by side is a prototype | `--pair`, `--form-factor`; [`every_form_factor.py`](every_form_factor.py) |
| 4 | One edit reloaded into a wall of devices | `--live` and scenario `matrix` **exist**; the two together is a prototype | [`reload_wall.py`](reload_wall.py) |
| 5 | A player that tries to get through onboarding to a goal | MCP tools and `check`'s one-level `navigation` **exist**; goal seeking is a prototype | [`goal_seeker.py`](goal_seeker.py) |
| 6 | The simulator as a device for Android Studio, from anywhere | **exists** | `--adb`, virtual gRPC emulator, `remote` on sim.coo.ee ([docs](../../../docs/SIMULATOR.md#as-a-device-adb-and-android-studio)) |
| 7 | Record a session by hand, replay it as a test | scenarios **exist**; recording one is a prototype | [`scenario_recorder.py`](scenario_recorder.py) |
| 8 | Chaos: the world going wrong while the app is used | each adversity **exists** as a command and in `check`; mixing them with use is a prototype | [`chaos_monkey.py`](chaos_monkey.py) |
| 9 | A contact sheet of every screen the app reaches | `check` screenshots and `matrix` **exist**; crawling deeper is a prototype | [`screen_gallery.py`](screen_gallery.py) |
| 10 | Android apps as parts of other programs, headless | **exists** | this Python client, `--control stdio`, `start`/`cmd`, plugins ([testing](../../../docs/TESTING.md)) |

## Running them

Each script takes an APK (or `--project`) and passes any options it does not know to the launch,
so `--window`, `--state`, `--device` and the rest work. `SIM_CLI` picks the simulator command, as
for the client.

```sh
cd clients/python
python3 examples/screen_gallery.py app-debug.apk --out build/gallery
python3 examples/goal_seeker.py app-debug.apk --goal Home
python3 examples/chaos_monkey.py app-debug.apk --seed 7 --steps 200
python3 examples/scenario_recorder.py app-debug.apk --window --out build/recorded.yaml
python3 examples/datalayer_fuzz.py wear-debug.apk --rounds 300
python3 examples/every_form_factor.py app-debug.apk
python3 examples/reload_wall.py --project ../.. --module samples:sysui --devices phone,tablet
```

What each writes is something the simulator already reads: the goal seeker's path, the chaos
monkey's repro and the recorder's output are `--scenario` files (YAML, written as one JSON object
per step), and the gallery, form factor and reload wall pages are plain HTML with screenshots.

`tests/test_examples.py` runs their loops against the fake simulator the client's tests use.

## What would make them features

- **Chaos and the recorder** want to be scenario steps of their own (`chaos: {seed, steps}`) and a
  `scenario record` command that listens to the window's own input, not a REPL.
- **The gallery and the goal seeker** share a crawler that wants to live beside `check`'s
  `navigation`, with screen identity from the hierarchy rather than from labels.
- **The reload wall** wants one build fanned out to many sessions by the supervisor, rather than
  the first session's `reload` building and the others finding it done.
- **The Data Layer fuzzer** wants the peer's frames recorded as a fixture, so a crash replays
  as a `--state` file.
