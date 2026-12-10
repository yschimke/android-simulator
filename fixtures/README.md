# Shared fixtures

Device fixtures (`--state` files, [Device state](../docs/SIMULATOR.md#device-state)) and the
[peers](../docs/SIMULATOR.md#peers) that play their devices, for setups more than one app needs.
Each works unchanged on its own or included from an app's own fixture:

```bash
android-simulator app.apk --state path/to/android-simulator/fixtures/headphones.yaml
```

```yaml
# an app's simulator/fixtures/pool.yaml
include:
  - ../../../android-simulator/fixtures/headphones.yaml   # relative to this file
  - ../../../android-simulator/fixtures/oauth/script.yaml
battery: { level: 40, plugged: none }                     # this file's sections come after
```

```python
Simulator(["app.apk"], state=["fixtures/headphones.yaml", {"battery": {"level": 40}}])
```

A fixture's peers and services run from its own directory, whichever file includes it, so the
paths inside it hold. The peers are Python 3 programs using this repository's client
(`clients/python`); they find it beside them, or an installed `android_simulator` package. Every
fixture declares `schema: android-simulator-state/v1` and is checked against
[the schema](../docs/schema/android-simulator-state.schema.json) by `test_fixtures.py` here, and
resolved by `:simulator-cli`'s `SharedFixturesTest`.

| Fixture | What is there | Needs |
| --- | --- | --- |
| [`headphones.yaml`](headphones.yaml) | Swimming headphones: an "OpenSwim Pro" Bluetooth headset connected over A2DP and HFP (battery 70%) whose vendor RFCOMM channel (`0xFEF0`) answers as Shokz's does, and the same headphones on USB as a mass-storage drive (`SWIM PRO`, volume `1A2B-3C4D`) | |
| [`nordic-uart.yaml`](nordic-uart.yaml) | A Nordic UART Service serial device (`UART-SIM`, `C0:FF:EE:00:4E:01`) advertising, a loopback: what the app writes to RX comes back on TX | |
| [`paired-watch.yaml`](paired-watch.yaml) | A watch paired over the Wearable Data Layer and connected (`watch-agent`, "Pixel Watch 3"), played by the agent's node; what the app sends it is logged | `--control stdio` |
| [`google-signin.yaml`](google-signin.yaml) | Sign in with Google: the device signed in as `tester@example.com`, Credential Manager answering Google ID requests with it, and the Firebase Auth emulator (project `demo-simulator`) accepting its token | the Firebase CLI |
| [`oauth/script.yaml`](oauth/script.yaml) | OAuth through a Custom Tab, no browser: `--browser script`, each page answered by a peer that signs in to Home Assistant and declines other servers | |
| [`oauth/host.yaml`](oauth/host.yaml) | OAuth through a Custom Tab in a host Chromium: `--browser host`, the test filling the page | a Chromium |
| [`oauth/device.yaml`](oauth/device.yaml) | OAuth through a Custom Tab in the device's own browser: `--browser device`, the test tapping and typing | a Chromium |
| [`home-assistant/instance.yaml`](home-assistant/instance.yaml) | A real Home Assistant (`ghcr.io/home-assistant/home-assistant:2026.11.1`, this directory's `configuration.yaml`), onboarded through its REST API with the owner `test` / `test`, at `http://10.0.2.2:8123` from the device | Docker |
| [`home-assistant/sign-in.yaml`](home-assistant/sign-in.yaml) | The instance plus `oauth/script.yaml`: the app's own OAuth sign-in to it completes with no typing | Docker |
| [`routes/city-jog.yaml`](routes/city-jog.yaml) | A 200-second jog out and back near Mountain View ([`city-jog.gpx`](routes/city-jog.gpx), 21 timed points at 3 m/s), played from launch: a fix a second through every location provider ([Location routes](../docs/SIMULATOR.md#location-routes)) | |

## Headphones

`peers/openswim_headset.py` acknowledges each request frame the app writes on the headset's
RFCOMM channel (a state query, a media key, a volume, working-mode, playback-order or EQ setter)
as the headset does: the `A5 5A` envelope, type `0x101`, the command's id with bit 15 set, and a
CRC-16/Modbus seeded `0x7649`. It keeps no state. Each request is logged as
`[peer headset] request …`. The USB drive's volume starts empty; an app's own file can attach
another drive (`usb: [{ op: attach, …, storage: { label: …, dir: … } }]`).

## Nordic UART

`peers/nus_serial.py` advertises the NUS service (`6e400001-…`) with RX (`6e400002-…`, write and
write without response) and TX (`6e400003-…`, notify). Each write is logged as
`[peer uart] rx <hex> <text>` and, by default, notified back on TX in 20-byte chunks.
`NUS_MODE=silent` only logs (the test answers with `bluetooth notify`), and `NUS_GREETING` is sent
once the app subscribes: set them in the peer's `env`, in a copy of the fixture. An app with a
protocol of its own over NUS (MeshCore's companion radio) needs a peer that speaks it, as
`meshcore-mobile`'s `scripts/simulator/fixtures/companion.yaml` has.

## Paired watch

`launch: { dataLayer: agent }` makes the control channel the watch, so it needs a driven launch
(the Python client, a scenario). The `dataLayer` section connects the watch node at start; it has
no capabilities, so add the ones the app looks for in the including file:

```yaml
include: [../../../android-simulator/fixtures/paired-watch.yaml]
dataLayer: [{ action: capabilities, capabilities: [horologist_watch] }]
```

`peers/watch_node.py` logs each frame the app sends the watch, a data item with its DataMap
(`[peer watch] data /path {…}`), a message or a request. It answers nothing: a request waits for
the test's `dataLayer` `reply` or times out.

## Google sign-in

The `auth` section is the device's Google account (`userId`, `email`, names) and is the `auth`
engine's baseline. With `credentials` `policy: auto`, a `GetGoogleIdOption` or
`GetSignInWithGoogleOption` gets a `GoogleIdTokenCredential` for the account, a JWT for the
request's server client id that nobody signs; the Auth emulator accepts it, real Firebase does
not. The account is new to the app (`filterByAuthorizedAccounts = true` finds none); add
`auth: { authorized: true }` for a returning user. The service starts
`firebase emulators:start --only auth --project demo-simulator` from `google-signin/` (its
`firebase.json`: Auth on 9099, the Hub on 4400, no UI) and `launch` points the simulator at it.
A `demo-*` suite keeps every account under its project whatever the app's options name, so the
`firebase` command's admin actions (`authListUsers`) see the app's sign-in.

## OAuth

All three modes run the app's own AppAuth (or other Custom Tabs) code: the authorization request,
the redirect to its scheme through the intent filters, and its token exchange.

- **`script`**: no browser. `peers/oauth_browser.py` answers each page the app opens. An
  authorization-code request to Home Assistant is signed in through HA's login flow API with the
  request's `client_id`, `redirect_uri` and PKCE `code_challenge`, as HA's login page does, so the
  code is real. Any other server's request is declined (`error=access_denied` with its `state`), as
  when the person taps Cancel on a consent screen, and a page that isn't one is backed out of.
  `OAUTH_ANSWER` (`login`, `deny`, `cancel`, `none`) and `OAUTH_USERNAME` / `OAUTH_PASSWORD` change
  it; `none` leaves every page to the test's `browser` command.
- **`host`**: the page loads in a Chromium the CLI drives; the test signs in with the `browser`
  command's `fill`, `click` and `wait`, and the redirect is handed to the device.
- **`device`**: the page is on the device's screen; the test taps and types into it.

The same shape serves any OAuth server that runs locally (Home Assistant, Nextcloud, Immich): a
`services` fixture starting it, plus one of these.

## Home Assistant

`home-assistant/instance.yaml` starts the pinned image with `configuration.yaml` mounted: no
`default_config`, so it starts in seconds and has only what the frontend brings in (auth,
onboarding, the REST and WebSocket APIs) and a few helpers (`input_boolean.kitchen_light`,
`input_number.thermostat`, `input_select.scene`, a template temperature sensor).
`onboard.py` creates the owner (`HA_USERNAME` / `HA_PASSWORD`, default `test` / `test`) and
completes onboarding (`core_config`, `analytics`); `HA_TOKEN_FILE` saves the owner's tokens. An
instance already answering on 8123 is reused as it is. The container is `android-simulator-ha`,
stopped with the simulator.

HA's IndieAuth checks an app's `redirect_uri` against its `client_id`: a `client_id` on the same
host passes, as do Home Assistant's own apps; an app whose `client_id` is a page on the web (a
`<link rel="redirect_uri">`) needs that page reachable from the container, which is the app's own
part of its setup, not this fixture's.
