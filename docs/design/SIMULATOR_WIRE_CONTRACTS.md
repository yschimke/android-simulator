# Wire contracts between simulator hosts

**Status:** review and proposal; first contract published. `wear-datalayer/1` is a schema,
[`docs/schema/wear-datalayer.schema.json`](../schema/wear-datalayer.schema.json), with a sample
transcript ([`fixtures/wire/wear-datalayer.jsonl`](../../fixtures/wire/wear-datalayer.jsonl)) and a
check ([`fixtures/test_wire.py`](../../fixtures/test_wire.py)) that the frame types and scopes it
lists are exactly the ones `DataLayer`, `ChannelPipes`, `DataLayerAgent`, `NetworkBeacon` and the hub
send and read. `sim-sysui/1`, the device's notifications between each app and the world, is drafted
the same way ([`docs/schema/sim-sysui.schema.json`](../schema/sim-sysui.schema.json); design in
[SIMULATOR_SYSUI_WORLD.md](SIMULATOR_SYSUI_WORLD.md)), and `sim-device-bus/1`, the device bus's
envelope and every op and event apps send each other
([`docs/schema/sim-device-bus.schema.json`](../schema/sim-device-bus.schema.json), transcript
[`fixtures/wire/sim-device-bus.jsonl`](../../fixtures/wire/sim-device-bus.jsonl)), checked against
the handlers in code. The rest is still proposal. This doc inventories every way one
simulator JVM talks to another — apps on one device, and devices across the Wearable Data Layer —
says which parts already work as language-neutral contracts and which only work because both ends
are Robolectric on a JVM, and proposes how to make them stable, versioned and checked, so that a
peer could be something else: a real emulator bridged in by an agent APK, a world in Rust or Wasm, a
browser page, a scripted test double.

Companion docs: [`SIMULATOR_PROTOCOL.md`](SIMULATOR_PROTOCOL.md) (the control channel, already a
schema), [`SIMULATOR_WORLD.md`](SIMULATOR_WORLD.md) (`binder-wire/1`, the one portable parcel form),
[`SIMULATOR_DATALAYER.md`](SIMULATOR_DATALAYER.md) (the Data Layer's behaviour).

## The surfaces today

```
                   ┌──────────────────── device "phone" ─────────────────────┐
 control channel   │  DataLayerHub #1 (device bus)                           │
 (JSON lines,      │   ├─ app A JVM ── DeviceBus ── request/reply/broadcast  │
  schema'd)  ────► │   ├─ app B JVM ── DeviceBus      ops: serviceBind, …    │
                   │   ├─ app A:remote JVM            binderTransact, …      │
                   │   └─ World (plain JVM, addr "android")  binder-wire/1   │
                   │  shared: /sdcard dir, FIFOs, PFD paths, -D properties   │
                   └──────────────┬──────────────────────────────────────────┘
                                  │ DataLayerHub #2 (Data Layer), one node per device,
                                  │ one connection per app that has Play services' Wearable
                   ┌──────────────┴─────────── device "watch" ───────────────┐
                   │  DataLayerHub #1' … the same shape                      │
                   └─────────────────────────────────────────────────────────┘
```

Five layers, from the bytes up:

| Layer | Where | Portable today? |
|---|---|---|
| **L0 transport**: framed JSON over a loopback TCP port or Unix socket, relayed by a hub | `DataLayerHub` (CLI side), `DataLayerLink` (simulator side) | **Yes.** 4-byte big-endian length, UTF-8 JSON object, ≤ 64 MiB. Undocumented outside KDoc. |
| **L1a device bus**: one hub per device, apps (and their processes) as nodes | `DeviceBus` | Envelope yes; **op bodies mostly no** (below). |
| **L1b Data Layer**: one hub across devices, one node per device, apps distinguished by `package` | `DataLayer`, `DataLayerAgent`, `ChannelPipes` | **Mostly yes.** Base64 payloads, JSON frames, already driven by a non-JVM peer (`--data-layer agent` from the control channel). |
| **L2 payload encodings**: how Android objects ride inside L1 | `Parcels`, `BinderParcels`, `ParcelItems`, `Intents`, `DeviceProviders.rows` | Split: `binder-wire/1`, cursor rows and DataMap bytes are portable; **`Parcel.marshall()` is Java serialization of Robolectric's `ShadowParcel` items** — readable only by another Robolectric JVM of a compatible version. |
| **L3 out-of-band**: what both sides assume without a frame | system properties, shared filesystem | **No.** 300+ `composeai.simulator.*` `-D` properties, `/sdcard` as a shared host directory, `ParcelFileDescriptor` and pipes as host paths/FIFOs. |

## L0: the transport

Published as `sim-transport/1` ([`sim-transport.schema.json`](../schema/sim-transport.schema.json)),
with a routing transcript (`fixtures/wire/sim-transport.jsonl`) that `fixtures/test_wire.py` checks
against the schema's rules and `DataLayerHubTest` replays against the hub. What a peer must do:

- Connect to the address it is given: a decimal loopback port, or an absolute Unix-socket path
  (sandboxed simulators).
- Exchange frames: `int32 BE length` + that many bytes of one UTF-8 JSON object. Max
  `64 * 1024 * 1024`. A length outside `[0, MAX]` closes the connection.
- Say `hello` within 30 s (`HELLO_DEADLINE_MILLIS`) or be dropped; at most 64 connections.
- The hub **routes by `to`**: a frame with one goes to the connections that said `hello` as that node
  (a Data Layer node has one per app), a frame without one to every other connection. It writes
  exactly one frame itself: `{"type":"bye","from":<node>,"package"?:<pkg>}` when a connection that
  said `hello` closes, or on `abandon(pkg)`.
- A frame for a node no connection has said `hello` as is held (≤ 4 MiB in all) and delivered after
  that node's `hello` is relayed; what is not claimed within the hello deadline is dropped. With
  on-demand start (`--apps`), a `request` to an app not running starts it, and waits however long
  that takes. Until what was held is all sent, frames for the node that joined queue behind it. A
  `reply` is never held: its node joined to ask, so one not joined has left (a process that joins
  as it next starts its ids again). What a connection sent that is still held when it closes is
  dropped before its `bye` goes out, so no node hears from it after hearing it left.

Since every node sees only what is for it, a device-bus app that joined early says `hello` again as
it starts serving, so the others know it runs. Both L1 protocols name a node's app `package`, the
field the hub reads, so its `bye` names the app on either bus.

## L1a: the device bus (apps on one device)

Published as `sim-device-bus/1`
([`sim-device-bus.schema.json`](../schema/sim-device-bus.schema.json)): every frame, and in
`$defs/ops` and `$defs/events` each op and event an app handles, with its direction, its thread
(`x-thread`), its ordering (`x-order`), the caller's timeout (`x-timeout-ms`), its request and reply
bodies and the errors it fails with (`x-errors`). The world's own ops are `sim-sysui/1`'s, whose
frames are these. `fixtures/test_wire.py` checks the catalogue against every `DeviceBus.on`,
`onBinderThread` and `onBroadcast` in `simulator/*/src/main`, so an op added in code without its
schema fails CI.

**Envelope** (`DeviceBus.java`, `World.kt`):

| `type` | Fields | Notes |
|---|---|---|
| `hello` | `from` (address), `pid`, `package`, `early`? | Address is `<package>`, `<package>:<process>`, or `android`. |
| `request` | `from`, `pid`, `package`, `to`, `id` (sender-scoped long), `op`, `body`, `early`? | Runs on the receiver's main looper, or a binder thread for ops registered with `onBinderThread`. |
| `reply` | `from`, `to`, `id`, `body` or `error` | `error` is sim-transport/1's `{"code", "message", "class"?}`: what the handler threw, `UNKNOWN_TRANSACTION` for no such op, `DEAD_OBJECT` when no one is left to answer. The requester's future fails with it (`BusError`). |
| `broadcast` | `from`, `event`, `body`, `early`? | To every other node; receiver runs it on its main looper. |
| `bye` | `from`, `package` | Written by the hub. Fails every request waiting on `from`; `onGone` listeners (binder death). |

Built-in op: `ping` (answered as soon as a node serves; used to wait for on-demand starts).

**Op catalogue**, in brief (the schema has each body):

| Area | Requests (`op`) | Broadcasts (`event`) | Body encoding |
|---|---|---|---|
| Binder | `binderTransact` (binder thread; oneway calls serialized per binder) | — | `items`: `binder-wire/1`, between every pair of nodes; `jser` only for an item with no binder-wire form, to a node that speaks `parcel-jser` |
| Services | `serviceStart`, `serviceStop`, `serviceBind`, `serviceUnbind`, `serviceTransact` | — | `intent`: `android-values/1`; bind answers a binder token; transact parcels as `binderTransact`'s |
| Broadcasts | `orderedTargets`, `orderedDeliver`, `grantClaim` | `intent` | `intent`, `extras`: `android-values/1` |
| Providers | `provider` (query/insert/update/delete/getType/call/openFile) | `notifyChange` | `values`/`extras`: `android-values/1`; cursor: typed rows `["i"|"f"|"s"|"b"|"n", v]` (portable) |
| PendingIntents | `pendingSend`, `pendingCancel` (binder thread) | — | `fillIn`: `android-values/1`; token `{id, life}` |
| Processes | `processExit` (never answered) | `processPermissions`, `processAppSettings` | JSON |
| Settings / clipboard | — | `setting`, `settingsSync`, `clipboard`, `clipboardSync` | JSON; clip `android-values/1` |
| App Functions | `appFunction.execute` | — | JSON |
| Launcher / screens | `activityResult`, `screenshot` | `foreground`, `label` | JSON; intents `android-values/1` |
| Wear complications | `complicationActivate`, `…Update`, `…Reevaluate`, `…Deactivate`, `…Data`, `…Tap` | `complicationRequestUpdate`, `watchfacePalette`, `watchfacePaletteSync` | `data`: `ComplicationData` as an `android-values/1` parcelable, plus a JSON summary |
| World | `worldServices`, `binderTransact` (to `android`) | — | JSON + `binder-wire/1` |

**Semantics a second implementation must match**, today found only in code:

- Threading: requests run on the receiver's main looper unless registered for a binder thread;
  binder-thread requests with the same order key (a binder's oneway calls) run serially in arrival
  order; others concurrently.
- Identity: the caller's address → `Binder.getCallingUid/Pid` (`DevicePeers.asCaller`), and a
  request from an app makes it visible to the receiver (`PackageVisibility.interacted`), as on a
  device.
- Lifetimes: `life` (a random per-JVM hex) in every binder and PendingIntent token; a token from a
  dead life is a dead object even if the address restarted. `bye` → `DeadObjectException` and
  `linkToDeath` recipients.
- Timeouts: 10 s per binder call (`BinderParcels.TIMEOUT_S`), 180 s for an on-demand start.
- Early join: a node that joined before serving marks its frames `early`; others ping it first.

## L1b: the Data Layer (across devices)

**Frames** (`DataLayer.frame(type)` adds `type` and `from` = node id; `sendFrame` adds `package` =
sending app):

| `type` | Fields | Scope |
|---|---|---|
| `hello` | `name`, `package`, `capabilities[]`, `reply`, `internet`?, `bluetooth`?, `nearby`?, `beacon`? | node-wide |
| `bye` | `package`? | node-wide (hub-written) |
| `capabilities` | `capabilities[]` | node-wide |
| `network` | `internet`, `bluetooth` | node-wide |
| `message` | `to`, `path`, `data` (b64), `requestId`? | same package only |
| `response` | `to`, `requestId`, `data`? \| `error` | same package |
| `data` | `uri` (`wear://<node>/<path>`), `data` (b64 or null), `assets` {key→sha1}, `assetBytes` {sha1→b64}, `deleted`?, `to`? | same package |
| `activity` / `activityResult` | `to`, `requestId`, `intent` (`Intents.toJson`) / `result`, `state` | same package |
| `oauth` / `oauthResult` | `to`, `requestId`, `url`, `package` / `responseUrl`, `errorCode` | same package |
| `channelOpen` / `channelData` / `channelEof` / `channelClose` | `to`, `token`, `path` / `data` (≤ 64 KiB) / — / `errorCode` | same package |

This is the closest thing to a finished contract: the agent mode already proves a non-Robolectric
peer works, every payload is opaque bytes the apps themselves produced (a DataMap is Play services'
own serialization, so any peer can store and forward it; `DataMapJson` is only a view), and the
delivery rules (same-package, sync on connect, unchanged puts not resent) are written down in
`SIMULATOR_DATALAYER.md`.

## Findings: what ties the contracts to Robolectric on a JVM

Ordered by how much they block another implementation.

1. **`Parcel.marshall()` on the device bus.** `Parcels.encode` and `BinderParcels.marshall` send
   base64 of Robolectric's `marshall()`, which is `ObjectOutputStream` over `ShadowParcel`'s
   item objects. Every `Intent`, `Bundle` and `ContentValues` crossed this way. Nothing but a
   Robolectric JVM with compatible shadow classes can read it — not a real device, not the world,
   not a different Robolectric version. **Done**: intents, bundles, content values, clips and
   `ComplicationData` cross as `android-values/1` (below), and every `binderTransact` and
   `serviceTransact` parcel crosses as `binder-wire/1` items between every pair of nodes; one with
   an item that has no binder-wire form crosses as `jser` only to a node whose `hello` speaks
   `parcel-jser`, and fails with `IllegalArgumentException` to any other.
2. **Two binder-reference forms.** Inside jser parcels a binder is the string
   `"\u0001composeai-binder\u0001<owner>\u0001<life>\u0001<id>"`; in `binder-wire/1` it is
   `{"owner","life","id"}`. The string form is an in-band sentinel that a real `String` extra could
   collide with.
3. **Intents over the Data Layer are lossy.** `Intents.toJson` writes extras as
   `String.valueOf(value)`, so a remote activity's `int`/`boolean`/`Bundle` extras arrive as strings,
   and `fromJson` cannot restore them. On a device `RemoteActivityHelper` keeps them typed.
   **Done**: the `activity` frame's intent is `android-values/1`'s; `Intents.toJson` is left for
   the control protocol's events, which people read.
4. **No version or capability negotiation.** Neither `hello` said which payload encodings it
   speaks, so changing one was a flag day. **Done for the device bus**: its `hello` carries
   `speaks` (`binder-wire/1` always, `parcel-jser` from a Robolectric JVM), and every running node
   answers a newcomer's first `hello` with its own, `to` it, so the newcomer learns what the nodes
   that joined before it speak. The Data Layer's `hello` has no `speaks` yet.
5. **The two `hello`s disagree with each other.** `from` is an app address on one bus and a node id
   on the other. (The device bus said `pkg` where the Data Layer and hub say `package`, so the hub's
   `bye` on the device bus never named the app; both now say `package`.) Ids are a
   sender-scoped `long` on one and an `int requestId` on the other. (Errors were a `busError` body
   on one bus and an `error` string on the other; both now carry sim-transport/1's `error`.)
6. **Out-of-band shared filesystem.** `/sdcard` is a host directory every app's JVM mounts
   (`DevicePeers.SDCARD_PROPERTY`); a `ParcelFileDescriptor` crosses as a host path, mode and
   position (`SimulatorShadowParcelFileDescriptor`, magic `PfDp`); `createPipe()` is a host FIFO with
   a marker-file handshake. A peer on another machine, in a browser, or a real device cannot open
   those. The contract needs either "nodes of one device share a filesystem namespace" stated as a
   precondition, or a stream-over-bus fallback (the Data Layer's channel frames are the pattern).
7. **Bootstrap through `-D` system properties.** Bus address, node id, peers, process name, pid,
   world on/off, sdcard, request timeout… 300+ `composeai.simulator.*` keys, read wherever they are
   needed. A non-JVM host needs a launch manifest (one JSON document, or env vars) instead.
8. **Java-isms in bodies.** Errors were `String.valueOf(exception)` (now an `error` code); components are
   `ComponentName.flattenToString()` (fine, but unspecified); service-bind answers depend on
   Robolectric's `ServiceConnection` behaviour (`nullBinding`).
9. **Broadcast-to-all relay.** Every frame reaches every node, each filters by `to`/`package`. A
   contract that says the hub routes by `to` (it already parses `to` for holds) lets a peer
   implement only what is addressed to it, and stops apps seeing each other's traffic.
10. **Unspecified Data Layer details**: `requestId` scope (per sender node, int), what an absent `to`
    means (all peers), asset digest (SHA-1 hex), `nearby`/`beacon` semantics, channel flow control
    (none: a writer never blocks), whether a node with several apps sends one `hello` per app (it
    does, the receiver merges by node id).

## Proposal: `sim-bus` contracts

Treat the inter-host protocols the way `SIMULATOR_PROTOCOL.md` treats the control channel: one
machine-readable source, generated docs and clients, checked in CI. Four documents, versioned
independently:

| Contract | Covers | First version from |
|---|---|---|
| `sim-transport/1` | L0: framing, limits, hello deadline, hub routing, `bye`, held requests | **Published**: `DataLayerHub`, routing by `to` |
| `sim-device-bus/1` | L1a envelope and each op's request/reply body | **Published**: `DeviceBus`'s frames and the op catalogue above; values in `android-values/1` |
| `wear-datalayer/1` | L1b frames | **Published**: `DataLayer`'s frames as they are, gaps (string extras, no channel flow control) noted in the schema |
| `android-values/1` | L2: how `Intent`, `Bundle`, `ContentValues`, `Cursor`, binder refs, file descriptors cross | `binder-wire/1` + `DataMapJson`'s typed values + `DeviceProviders.rows` |

Concretely:

1. **Schemas.** `docs/schema/sim-transport.schema.json`, `sim-device-bus.schema.json`,
   `wear-datalayer.schema.json`, JSON Schema 2020-12 like the control schema, one `$defs` entry per
   frame type and per op (`request` and `reply` bodies). Generate a markdown reference and a Python
   client from them with `scripts/control_protocol.py`'s machinery.
2. **One `hello`.** Both buses send
   `{"type":"hello","proto":"sim-device-bus/1"|"wear-datalayer/1","from","package","process"?,"pid"?,"speaks":["binder-wire/1","android-values/1","parcel-jser/robolectric-4.x"]}`.
   (`package` is done; there is no `pkg` to keep reading.) A sender picks the best encoding both sides list; the jser form
   becomes a named, optional, deprecated encoding instead of the default. **Done on the device
   bus** for parcels: `speaks` is `["binder-wire/1", "parcel-jser"]` from an app and
   `["binder-wire/1"]` from the world. The other bodies are `android-values/1` unconditionally,
   so it needs no entry.
3. **`android-values/1`.** A typed JSON value per Android type, reusing what exists. Intents and
   bundles are published ([`android-values.schema.json`](../schema/android-values.schema.json),
   `AndroidValues` in `:simulator-core`), first for the world's `PendingIntent` records. **Done**
   for every device-bus body and the Data Layer's `activity` frame, with `parcelable` as items, a
   `binder` tag, `h`/`y` for shorts and bytes, `contentValues`, `clip`, and an intent's `clipData`
   and `selector`. A value none of these carries (a `Serializable`, a parcelable holding a file
   descriptor) is still `parcel`, its one-entry bundle marshalled:
   - Parcel: `binder-wire/1` items, unchanged.
   - `Bundle`/extras: `{key: [tag, value]}` with the DataMap tag set (`i`,`l`,`f`,`d`,`z`,`s`,`b`,
     arrays, nested bundle, `parcelable` → `{class, items}` written by its `writeToParcel` as
     items). A `Parcelable` class only the receiving app has still unparcels there, as on a device.
   - `Intent`: `{action, data, type, component, package, categories, flags, extras: Bundle,
     clipData?, selector?}`, replacing both the jser form and the lossy `Intents.toJson`.
   - `ContentValues`: a `Bundle` without parcelables. Cursor: today's typed rows.
   - Binder: `{"owner","life","id"}` everywhere; the sentinel string goes.
   - File descriptor: `{"path", "mode", "position"}` under a stated shared-filesystem precondition,
     plus `{"stream": <channel token>}` for peers that do not share it, using the Data Layer's
     channel frames.
   - Errors: `{"error": {"code": <EX_* or status>, "class"?, "message"}}` in the envelope on both
     buses, replacing `busError` and `String.valueOf(e)`. **Done**: sim-transport/1's
     `$defs/error`, `BusError` in `:simulator-core` and `:simulator-world`; a device bus `reply`,
     a Data Layer `response` and a bridged `notificationActResult` carry it.
4. **Write down the semantics** next to each op in the schema (`x-thread: main|binder`,
   `x-order: per-binder-oneway`, `x-timeout-ms`, `x-on-gone`) so a port knows what it must
   reproduce, not just what to parse. **Done** in `sim-device-bus/1` as `x-thread`, `x-order`,
   `x-timeout-ms` and `x-errors`; what a node's `bye` does is the `bye` frame's, the same for every
   op.
5. **Launch manifest.** One JSON document per node (`--manifest <file>` or an env var holding it):
   node id, device, bus address, process, peers, world, sdcard, timeouts. The JVM launcher keeps
   writing `-D` properties from it; other hosts read the document. **Done** as `sim-launch/1`
   ([`docs/schema/sim-launch.schema.json`](../schema/sim-launch.schema.json),
   `LaunchManifest` in `:simulator-launch`): a node's address, package and device, and its device
   bus (hub, peers, sdcard, background, one process, world), processes and Data Layer node. Both
   launchers (`AppSimulatorLauncher` and the CLI's device bus) build one per simulator JVM and
   turn it into the `-D` properties the JVM reads, so the properties a bus needs are written in one
   place; `DeviceBusNode.from_manifest` reads the document, and the conformance peer joins from
   one. `fixtures/wire/sim-launch.json` is the example both sides check. Timeouts stay in the
   per-op schema (`x-timeout-ms`), not the manifest. The simulator JVM still reads properties, not
   the document: a JVM has nothing to gain from parsing JSON it was launched with.
6. **Conformance kit.** Recorded transcripts (hello → ops → bye) as fixtures under `fixtures/bus/`,
   replayed against both sides in CI, and a second, non-Robolectric peer in the build:
   - the World already is one for `binderTransact` with items;
   - a small Python peer in `clients/python` that joins a device bus, exposes a bound service
     answering one AIDL method over `binder-wire/1`, and a Data Layer node that echoes messages —
     run against a sample app in `robolectricTest`. **Done for the device bus**:
     `android_simulator.devicebus.DeviceBusNode`, plain Python, joins a real hub with the real
     world in `DeviceBusConformanceTest` (`:simulator-cli`): it calls ThermalService, exports a
     listener the world calls back (oneway), hears UNKNOWN_TRANSACTION for an op the world does not
     handle, and checks every frame it sent and read with `scripts/wire_check.py`. The Data Layer
     echo node is left.
   A schema-validating debug mode in `DeviceBus`/`DataLayer` (as `SIMULATOR_PROTOCOL.md` plans for
   `Session`) catches drift in every existing test. **Done, at the hub**: with `SIM_WIRE_LOG` set to
   a directory, each `DataLayerHub` records every frame it routes, its own `bye`s included, and
   `scripts/wire_check.py` validates a recording against the schemas: each frame against its bus,
   each reply's body against its op's reply, each request against a node that said `hello`. The
   hub sees every node's frames, so nothing in the simulator JVMs carries a validator, and CI's
   service end-to-end job checks the paired phone and watch's recordings.

## Efficiency: what the contracts let the simulator stop doing

Every app, every extra process of an app and every paired device is a simulator JVM of its own:
about 530 MB and several seconds to start (a second phone app on screen 6.5 s after it was asked for,
[`SIMULATOR.md`](../SIMULATOR.md)). A peer that only has to *speak the contract*, rather than
run an APK under Robolectric, costs a thread. So the biggest savings come from replacing a JVM with a
peer where nobody needs the far side's real code. Shaving microseconds off a frame matters much less.
Ranked by what they save:

1. **Replayed peers instead of a second device.** A watch app tested against its phone needs a phone
   JVM today, or an agent that drives `--data-layer agent` by hand. A recorded `wear-datalayer/1`
   transcript, in the fixture's format, can be replayed by a peer in the CLI's own JVM. That peer
   answers `hello`, syncs the recorded `data` items, and answers each `message` request with the
   recorded `response` for its path. The second JVM goes (about 530 MB and its start-up), and the run
   becomes deterministic. Recording is a tap on the hub (`DataLayerHub.onFrame` already sees every
   frame). The schema is what makes a recording a stable artifact rather than a dump of today's
   internals. Same idea on the device bus once ops are schema'd: an app that only *queries* another
   (a provider, a bound service, a `PendingIntent`) can be served a recording instead of starting it.
2. **Device-wide state in one owner, not N copies.** `DeviceSettings`, `DeviceClipboard` and
   `WatchFaceDynamicColors` keep a copy in every app and reconcile by broadcast. A newcomer
   broadcasts `settingsSync` with `ask`, and each app already there broadcasts all of its changes to
   every app. Joining a device of N apps therefore costs O(N) broadcasts of the full state, each
   parsed by N−1 JVMs. As services of the world (`SIMULATOR_WORLD.md`), they are one store and one
   request per change. That is only cheap to port once the ops are contracts rather than code. The system UI is the largest case: [`SIMULATOR_SYSUI_WORLD.md`](SIMULATOR_SYSUI_WORLD.md).
3. **Route by the envelope instead of relaying to everyone.** The hub sends every frame to every
   connection, and each JVM parses it (Android's `org.json`, under Robolectric) only to drop most of
   them. Data items of tens of KB (Home Assistant's dashboards) reach every Wearable-using app on both
   devices. `wear-datalayer/1` now writes down `to` and `x-scope`, so the hub can deliver an app-scope
   frame only to connections of that node and package. That is one parse in the hub instead of N−1
   parses in simulators. **Done by node** (`sim-transport/1`): a frame with a `to` reaches that node's
   connections alone. `DeviceBus` used to learn which apps run by overhearing their traffic; presence
   now comes from `hello` (said again by an app that joined early, as it starts serving) and `bye`.
   Left: on the Data Layer, an app-scope frame still reaches every app of its node, which drops the
   others' (routing by `package` too).
4. **Bulk bytes without base64 and two hops.** A world call is about 130 µs, mostly the JSON frame
   and its two loopback hops through the hub (`SIMULATOR_WORLD.md`). Channel data, assets and parcels
   pay 33 % base64 inflation plus string copies at both ends and in the hub. A `sim-transport/2`,
   negotiated through `hello.speaks`, could carry binary attachments after the JSON header and let
   two nodes that talk a lot open a direct socket, with the hub as rendezvous only. Worth it for
   channels and media; small next to items 1–3.

Not helped: an app's own extra processes (`android:process`) run its code, so each still needs a
simulator. The contracts let their *callers* be anything; they do not make the processes cheaper.

## What a different host would then need

| To be… | It implements |
|---|---|
| A world in Rust/Wasm | `sim-transport/1` + `binderTransact` with `binder-wire/1` (already possible today) |
| A scripted test double for "the other app" | transport + the ops it serves, values in `android-values/1` |
| A real emulator/device joined to a simulated device | an agent APK bridging `binderTransact`, `serviceBind`, `intent`, `provider` to real Binder calls, using `android-values/1` both ways; file descriptors as streams |
| A real watch/phone joined over the Data Layer | a companion APK that maps `wear-datalayer/1` frames to the real `DataClient`/`MessageClient`/`ChannelClient` (all payloads are already the apps' own bytes) |
| A browser peer (e.g. the service's pages) | transport over a WebSocket (same frames, the length prefix replaced by the message boundary) + the frames it uses |

## Suggested order

| Step | Size |
|---|---|
| Transport doc + schema for both envelopes and all `wear-datalayer` frames; validating debug mode. `sim-transport/1`, `wear-datalayer/1` and `sim-device-bus/1` **done**; the debug mode **done** (`SIM_WIRE_LOG`, `scripts/wire_check.py`) | 1–2 days |
| `hello.speaks` negotiation; app-to-app `binderTransact` over `binder-wire/1` when both speak it (World path generalised); jser kept as fallback. **Done**: binder-wire/1 is every node's default, jser a negotiated fallback for items with no binder-wire form | 2–3 days |
| `android-values/1` for `Intent`/`Bundle`/`ContentValues`; switch `Parcels` and the Data Layer's `activity` frame to it (fixes typed remote extras). **Done**: every device-bus body and the `activity` frame; no jser left but the negotiated parcel fallback and `parcel` values | 3–4 days |
| Unified error envelope; hub routes by `to`. Both **done** (`sim-transport/1`, above) | 1 day |
| Per-op body schemas with semantic annotations. **Done** for `sim-device-bus/1` and `sim-sysui/1` (`x-thread`, `x-order`, `x-timeout-ms`, `x-errors`) | 2–3 days |
| Python conformance peer + recorded fixtures in CI. **Done** for the device bus (`DeviceBusNode`, `DeviceBusConformanceTest`; recorded fixtures under `fixtures/wire/`, live recordings checked by `wire_check.py`) | 2–3 days |
| Launch manifest; stream fallback for file descriptors. The manifest **done** (`sim-launch/1`) | 2–4 days |

The first win, publishing `wear-datalayer/1`, is done: the Data Layer was already portable apart
from typed intent extras, so the schema mostly writes down what was there. The best next step for
efficiency is the replayed peer (above), which builds on it directly.
The device bus is the real work, and its blocker is a single choice: make `binder-wire/1` (and
`android-values/1` built on it) the default encoding between apps, not only towards the world.
