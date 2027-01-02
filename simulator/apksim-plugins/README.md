# Plugins for apksim

What we add to [aglose/apksim](https://github.com/aglose/apksim), the engine behind `--backend aglose`. The
layout and what is still to move are in
[#778](https://github.com/yschimke/android-simulator/issues/778).

**What goes here.** How Android behaves on any kind of device is apksim's: a phone, a watch, a car, a headset,
glasses. A vendor's services (Play services), what one product needs and our own tools that look into the app are
plugins.

**How one is built.** `<id>/` is a Gradle module `:simulator-apksim-plugin-<id>` whose jar is `<id>.jar`, with
a class that implements `ApksimPlugin` and names itself in `META-INF/apksim-plugin.properties`. It compiles
against `api/`, which is Android and apksim's `dev.apksim.plugin` and nothing else of apksim: the sources of
the commit `apksimPluginApi` names in `gradle/libs.versions.toml`. To compile against a checkout of apksim,
add `-Pandroid-simulator.apksimSource=<dir>`.

**How one is run.** The distribution has them in `lib-apksim-plugins/`, and `aglose-bridge` passes a launch
the ones it needs (`--plugin <jar>`). A launch without one loads nothing of it. Its commands are apksim
control commands, so `AgloseBridge` sends them as any other.

**A new hook** is for the fork first, and goes to apksim from there. When the fork's `dev.apksim.plugin` changes,
bump `apksimPluginApi`.

| Plugin | What it is |
| --- | --- |
| [`play-services`](play-services/README.md) | Google Play services and the Play Store for Google's own clients |
| [`inspect`](inspect/README.md) | What looks into a running app: StrictMode, leaked activities, the Material theme |
| [`privacy`](privacy/README.md) | Which code in the app reads personal data |
| [`app-data`](app-data/README.md) | What the app keeps (databases, preferences, DataStores) and what its content providers answer |
| [`app-functions`](app-functions/README.md) | App Functions: an app that finds and calls its own |
| [`firebase-auth`](firebase-auth/README.md) | The simulator's own Firebase Auth emulator, where the made-up Google account can sign in |
| [`host`](host/README.md) | Links, shares, file pickers and the clipboard, for the desktop window |
| [`wear-renderers`](wear-renderers/README.md) | The simulator's own renderers for Wear tiles and widgets. Not in the distribution yet |
| [`watch-face-push`](watch-face-push/README.md) | Watch Face Push: the watch faces that an app installs |

Each but `host` has a `check.sh` (`firebase-auth` is in that of `play-services`, and `privacy` in that of `inspect`), which drives a real app on apksim. `apksim-plugins.yml` runs them in CI.
