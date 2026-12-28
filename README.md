# android-simulator

Run Android, Wear OS, car, AI-glasses and Android XR APKs directly on the JVM — on
[apksim](docs/SIMULATOR.md#apksim-the-default-on-linux-and-macs) on Linux and Apple silicon Macs, and on Robolectric's simulator
elsewhere — with a desktop window, a JSON-lines `--control stdio` channel for agents, virtual
ADB/gRPC device hosting, paired phone + watch Data Layer, live reload, and desktop host builds of
native libraries.

Extracted from [yschimke/compose-ai-tools](https://github.com/yschimke/compose-ai-tools). See
[`docs/SIMULATOR.md`](docs/SIMULATOR.md) for the full reference and
[`docs/STORE_SCREENSHOTS.md`](docs/STORE_SCREENSHOTS.md) for Fastlane / Gradle Play Publisher
(AGPP) store screenshot automation.

**Getting started — desktop, agent or agent plugin:** <https://preview.coo.ee/start/>.

## Install

```sh
curl -fsSL https://raw.githubusercontent.com/yschimke/android-simulator/main/scripts/install.sh | bash
```

installs the newest release's `android-simulator-<version>.tar.gz` under
`~/.local/share/android-simulator/` and links `~/.local/bin/android-simulator`; it needs Java 21.
`android-simulator self-update` installs the newest release over it later (`self-update <version>`
for a given one). The installer packages below bring their own Java and update through their own
package manager.

### For agents

In Claude Code, the `android-simulator` plugin installs the skill and the MCP server, and its
setup skill offers to install the command when it is missing:

```text
/plugin marketplace add yschimke/compose-agent-plugins
/plugin install android-simulator@compose-agent-plugins
```

In Codex, add the same marketplace (`codex plugin marketplace add yschimke/compose-agent-plugins`)
and enable `android-simulator` from `/plugins`. Other hosts are in the
[host setup notes](https://github.com/yschimke/compose-agent-plugins/blob/main/docs/host-setup.md).

Without a plugin, `android-simulator mcp serve` is an MCP server on stdio with the `simulator_*`
tools: launch an APK, drive it, take screenshots and read its logs. Register it with your agent host as a stdio server
whose command is `android-simulator` and whose arguments are `mcp serve`, for example in Claude
Code:

```sh
claude mcp add android-simulator -- android-simulator mcp serve
```

To test an agent against your app's [App Functions](https://developer.android.com/ai/appfunctions),
start the server with `--app-functions` (or pass `appFunctions: true` to `simulator_launch`): each
function the launched app declares becomes a tool of its own, `app_<function>`, whose schemas are
the function's parameters and return value, and calling it runs the app's `AppFunctionService` as
Android does for an agent ([docs](docs/SIMULATOR.md#app-functions-as-mcp-tools)).

When driving the simulator directly from shell tools without MCP, the built-in session daemon keeps
`--control stdio` open across commands and demultiplexes async events:

```sh
android-simulator start app-debug.apk               # or --project . --module :app --pair-module :wear
android-simulator cmd tap --text "Settings"
android-simulator cmd --device watch hierarchy --flat
android-simulator events
android-simulator logs
android-simulator stop
```

### On sim.coo.ee

`android-simulator remote` runs an app on a deployed simulator service (default `https://sim.coo.ee`)
and drives it from here, with the same `--control stdio` and `start`/`cmd` as a local launch, or
downloads its APKs and runs them locally:

```sh
android-simulator remote login
android-simulator remote run confetti --mode paired --window
android-simulator start --server sim.coo.ee confetti && android-simulator cmd tap --text Next
android-simulator remote local confetti --mode paired
```

See [`docs/SIMULATOR.md`](docs/SIMULATOR.md#on-a-simulator-service).

To run the same service on your own machine or network, see
[`docs/SELF_HOSTING.md`](docs/SELF_HOSTING.md).

## Downloads

Each [release](https://github.com/yschimke/android-simulator/releases/latest) has:

| | |
|---|---|
| `android-simulator-<version>-linux-x64.deb` | Debian and Ubuntu: `/opt/android-simulator`, with `android-simulator` on the `PATH` |
| `android-simulator-<version>-windows-x64.msi` | Windows: `Program Files\android-simulator\android-simulator.exe` |
| `android-simulator-<version>-macos-arm64.dmg` | macOS on Apple silicon: `android-simulator.app` |
| `android-simulator-<version>.tar.gz` | any supported OS with Java 21: `bin/android-simulator` |
| `SHA256SUMS-<platform>` | each installer's checksum, for `sha256sum -c` |
| `android-simulator-<version>.tar.gz.sha256` | the archive's checksum, for `sha256sum -c` |

The simulator runs on Linux, Windows and Apple silicon Macs. Intel Macs are not supported: there is
no installer or host native library build for them.

The installers bring their own Java 21, which runs the simulator too. Every way needs an Android
SDK platform for the simulator's `android.jar`, which no installer can carry (the SDK's license
does not allow passing it on). It is found in the `local.properties` (`sdk.dir`) of the build above
the APK, `--project` or working directory; else under `ANDROID_HOME` / `ANDROID_SDK_ROOT`; else
where Android Studio installs its SDK (`~/Android/Sdk`, `~/Library/Android/sdk`,
`%LOCALAPPDATA%\Android\Sdk`). Without Studio, `sdkmanager "platforms;android-36"` installs the
one platform it needs. On Arch
Linux, the `android-simulator` pacman repository has `android-simulator-bin`; see
[`docs/desktop-linux.md`](docs/desktop-linux.md), which also covers the `.deb` and fractional
scaling (`ANDROID_SIMULATOR_UI_SCALE`).

On Linux and Apple silicon Macs the first launch downloads apksim's build (about 420 MB, once) into
`~/.cache/composeai/simulator/aglose-apksim`. `--backend robolectric`, or
`ANDROID_SIMULATOR_BACKEND=robolectric`, runs an app on Robolectric instead.

There, the first launch at each API level downloads Robolectric's `android-all` jar for it (about 200 MB)
into `~/.cache/composeai/robolectric-deps`: from Google's mirror of Maven Central, then Maven
Central, retrying a 429 Too Many Requests after a back-off, and checked against its SHA-512.
`ANDROID_SIMULATOR_MAVEN_REPO=google` uses the mirror only, `central` Maven Central only, or give
any Maven repository's URL.

The installers are unsigned and not notarised, and nothing updates itself: on macOS, open the app
once from the Finder's context menu (Open) to get past Gatekeeper; uninstall through the OS's own
package manager. `android-simulator desktop install <app.apk>` then gives an APK a launcher of its
own ([`docs/SIMULATOR.md`](docs/SIMULATOR.md#installing-an-app)).

## Modules

- `simulator/plugin-api` — published `ServiceLoader` SPI (`ee.schimke.composeai:simulator-plugin-api`)
  for built-in GMS/Play/Health Connect/Firebase modules and custom app plugins (`--plugin`).
- `simulator/core` — shared Robolectric simulator core, navigation, displays, inputs, networking,
  media, permissions, notifications, background work, AppSearch, APK dex-to-jar converter.
- `simulator/wearable` — paired phone + Wear OS Wearable Data Layer and companion shadows.
- `simulator/mobile` — phone launcher, system UI, lock screen, AppWidget hosting.
- `simulator/wear` — Wear OS launcher, tiles, watch faces, Watch Face Push, complications.
- `simulator/car` — a Car App Library templates host for the car form factor.
- `simulator/gms-*`, `simulator/play-*`, `simulator/health-connect`, `simulator/firebase*` — built-in
  `SimulatorPlugin` modules for Google Play services, Play Billing/Core, Health Connect, and Firebase.
- `simulator/nano` — a container image with an open model standing in for Gemini Nano, shared by any
  number of simulators.
- `simulator/host` — `LaunchMain`, control protocol, `-javaagent` hot-swap, and plugin host.
- `simulator/cli` — `android-simulator` CLI, supervisor, pool, paired launch, live reload,
  scenario runner, virtual ADB/gRPC device, DWF runtime resolver, and `HostNativesProvision`.
- `system-apps/` — real apps standing in for those an emulator comes with (a clock, Settings),
  bundled ahead of time into the release's `lib-apps/`.
- `host-natives/` — desktop host builds of Android native libraries (`graphics-path`, `filament`,
  `rive`) and their index.

## Build & test

Requires JDK 17+ for Gradle and an Android SDK platform (`ANDROID_HOME` with `platforms/android-36`).

```sh
./gradlew check :simulator-cli:installDist
```

## License

Apache License, Version 2.0: see [`LICENSE`](LICENSE). The `host-natives/` libraries carry their
upstream projects' licences in their `NOTICE` files.
