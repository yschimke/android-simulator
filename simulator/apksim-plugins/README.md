# Plugins for apksim

What we add to [aglose/apksim](https://github.com/aglose/apksim), the engine behind `--backend aglose`. The
layout and what is still to move are in
[#778](https://github.com/yschimke/android-simulator/issues/778).

**What goes here.** If a device with only the app and Android on it does something, it is apksim's. Another
company's app or service (Play services), another device that hosts the app (a car, a headset, glasses) and
our own tools that look into the app are plugins.

**How one is built.** `<id>/` is a Gradle module `:simulator-apksim-plugin-<id>` whose jar is `<id>.jar`, with
a class that implements `ApksimPlugin` and names itself in `META-INF/apksim-plugin.properties`. It compiles
against `api/`, which is Android and apksim's `dev.apksim.plugin` and nothing else of apksim: the sources of
the commit `apksimPluginApi` names in `gradle/libs.versions.toml`. To compile against a checkout of apksim,
add `-Pandroid-simulator.apksimSource=<dir>`.

**How one is run.** The distribution has them in `lib-apksim-plugins/`, and `aglose-bridge` passes a launch
the ones it needs (`--plugin <jar>`). A launch without one loads nothing of it. Its commands are apksim
control commands, so `AgloseBridge` sends them as any other.

**A new hook** goes into the fork's `dev.apksim.plugin`, once a plugin here needs it. Then bump
`apksimPluginApi`.

| Plugin | What it is |
| --- | --- |
| [`car`](car/README.md) | A car's host for Car App Library apps |
| [`play-services`](play-services/README.md) | Google Play services and the Play Store for Google's own clients |
| [`xr`](xr/README.md) | An Android XR headset for Jetpack XR apps |
| [`inspect`](inspect/README.md) | What looks into a running app: StrictMode, leaked activities, the Material theme |

Each has a `check.sh`, which drives a real app on apksim. `apksim-plugins.yml` runs them in CI.
