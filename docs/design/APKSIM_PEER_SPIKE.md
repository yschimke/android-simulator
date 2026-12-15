# Spike: apksim as a bus peer, and in a Wear pairing

**Status:** time-boxed feasibility spike (about two hours), December 2026. Evidence and a
recommendation, not production code. It builds on PR #610 (`ApksimBridge.kt`, `android-simulator
apksim-bridge`), which drives an apksim app from the control channel but joins no bus.

**Short answer:** yes on every question that matters. Our own code runs inside an apksim app's
process three ways, with no APK rewrite needed. That code reaches a host hub over loopback TCP or a
Unix socket. Cross-app calls are refused in four droidsim methods, and an injected proxy sees each
call before it is refused. An unmodified Wear OS APK (`samples/datalayer/watch`) launched under
`--profile wear` received a Data Layer message from a Robolectric phone (`samples/datalayer/phone`)
through a hub. The watch screen read **"Watch got hi 1"** and the phone's read **"Phone: 1 sent to
1"**.

Everything here depends on apksim internals that are undocumented or only half documented. The
section [What depends on apksim internals](#what-depends-on-apksim-internals) rates each one.

## Setup

| | |
| --- | --- |
| Android CLI | `/opt/android-sdk/cmdline-tools/latest/bin/android`, `--version` 1.1.17205650 |
| apksim | `droidsim 0.1.0-bazel (commit bazel; framework android-17.0.0_r1, Android 17 API 37; packaged)`, pack at `~/.android/cli/packs/1.1.17205650/apksim` (319.5 MB download, 706 MB unpacked) |
| Host | Linux x86_64 cloud container, 4 cores, **no IPv6** (`socket(AF_INET6)` fails with `EAFNOSUPPORT`, in Python too), no GPU (software renderer), JDK 17 default, JDK 21 at `/usr/lib/jvm/java-21-openjdk-amd64` |
| APKs | `scripts/spikes/apksim/probe/build.sh`: hand-built with `javac`/`d8`/`aapt2`/`zipalign`/`apksigner`, v2-signed by a throwaway keystore. `samples/datalayer/{phone,watch}` debug builds. |

Every command below uses `A="android --no-metrics apksim --"` with `ANDROID_CLI_APKSIM=1`.

### Spike files

All the spike files are under `scripts/spikes/apksim/`, and none of them is wired into the build.

- **`probe/build.sh`** builds these APKs and jars:
  - `spike.probe`, in four variants: with and without `INTERNET`, and with and without an injected
    `classes2.dex`;
  - `spike.peer`, which has an exported activity, service, provider and receiver;
  - `agent.jar`, the injected code as a dex jar.
- **`probe/inject/spike/inject/`** holds the injected code:
  - `Agent` runs the socket and cross-app probes;
  - `Boot` is a `main_class` wrapper around `com.droidsim.Bootstrap`;
  - `Hooks` is an `IActivityManager` / `IActivityTaskManager` proxy.
- **`wearshim/build.sh`** builds the Data Layer shim, which has three parts:
  - a replacement `com.google.android.gms.wearable.Wearable`;
  - `spike.wear.SpikeClients`, a `MessageClient` and `NodeClient` that speak wear-datalayer/1 to a
    hub;
  - `spike.wear.WearBoot`, which installs the shim into the app's class loader.
- **`hub_standin.py`** is a sim-transport/1 hub stand-in. It does length-prefixed JSON on TCP or a
  Unix socket and relays frames like `DataLayerHub`. Without `--relay-only`, it also answers a hello
  with a hello and a `/spike/ping` message.

## Q1: code injection into the apksim app process

**Verdict: works.** Three routes work. The best route needs no APK change: the wrapper's own
`--set` flag.

### How the wrapper starts the engine

I captured the engine's command line with `/proc/<pid>/cmdline` during a run:

```
host/bin/apksim_engine --config ~/.apksim/run/<inst>/launcher.conf
  --set sysprop = droidsim.renderer=auto --set sysprop = droidsim.audio=auto
  --set sysprop = droidsim.anr_timeout_ms=5000 --set sysprop = droidsim.run_start_ms=...
  -- --run=<package> --timeout=8 --webview-apk=.../webview/webview.apk
```

The generated `launcher.conf` is a plain `key = value` file with `var.H`, `var.SYSROOT` and
`${...}` expansion. Its keys include the following:

- `boot_classpath` and `boot_classpath_locations`, which list 53 jars;
- `image = boot.art:boot-framework-adservices.art`;
- `classpath = ${SYSROOT}/system/framework/droidsim-bootstrap.jar`;
- `main_class = com.droidsim.Bootstrap`;
- `hidden_api = off`;
- `env = ...` and `sysprop = ...` lines.

The arguments after `--` go to `Bootstrap.main`. The engine's environment carries `DROIDSIM_ROOT`,
`DROIDSIM_SYSROOT`, `DROIDSIM_INSTANCE`, `DROIDSIM_INSTANCE_DIR` and `DROIDSIM_HOST`.

### Route A: the wrapper's `--set` (recommended)

The `--set` flag is undocumented in `help`. It is mentioned only in a comment in
`sysroot/droidsim.prop`: "droidsim --set 'sysprop = key=value'". Any launcher.conf key you pass to
`android apksim -- <apk> ...` this way is applied, including `boot_classpath`, `classpath` and
`main_class`. The wrapper rejects `--set` placed after `--`, where the launch-intent extras go:
`droidsim run: unknown argument '--set'`.

Here is the run, with `probe.apk` holding no injected code:

```sh
BCP=<boot_classpath from launcher.conf>; BCL=<boot_classpath_locations>
$A probe.apk --headless --instance spk-w --timeout 4 \
  --set "boot_classpath = $BCP:$PWD/out/agent.jar" \
  --set "boot_classpath_locations = $BCL:$PWD/out/agent.jar" \
  --set 'sysprop = spike.hub=127.0.0.1:47001'
```
```
I SPIKE   : agent loaded by java.lang.BootClassLoader@fd0b11b in pid 10273
I SPIKE   : sysprop spike.hub=127.0.0.1:47001
I SPIKE   : tcp4: connected to 127.0.0.1:47001 with Os.socket(AF_INET)
```

The app's own `Class.forName("spike.inject.Agent")` resolves the class through the boot class
loader. Appending to the boot classpath after the jars that the boot image covers is accepted: ART
starts with no complaint and no measurable slowdown.

**Precedence:** I also ran `probe-inj.apk`, which carries its own `spike.inject.Agent` in
`classes2.dex`, with the same boot classpath. The log still said `agent loaded by
java.lang.BootClassLoader`, so a boot-classpath class shadows the app's own copy.

There is a catch. A boot-classpath class can link only against other boot-classpath classes. Q4b
covers what that means for Play services.

`--set 'classpath = X.jar:${SYSROOT}/system/framework/droidsim-bootstrap.jar' --set 'main_class =
spike.inject.Boot'` also works through the wrapper. Our `main` runs before droidsim's and then
calls `com.droidsim.Bootstrap.main(args)`:

```
I SPIKE   : Boot.main before Bootstrap; loader=dalvik.system.PathClassLoader[...agent.jar, ...droidsim-bootstrap.jar]
I SPIKE   : Boot: app spike.probe is up; app loader=dalvik.system.PathClassLoader[...base.apk]
```

Code on the `classpath` is invisible to the app: `no injected agent: ClassNotFoundException`. The
app's `PathClassLoader` has the boot class loader as its parent, not the system class loader. Code
that runs from `main_class` can still reach into the app, as `WearBoot` does in Q4b.

### Route B: calling the engine directly with a copied config

I copied `launcher.conf`, set `instance = spk-eng`, and ran `apksim_engine --config copy.conf --set
... -- --run=spike.probe --timeout=8 --webview-apk=...`. It behaves the same as Route A. The
engine needs nothing from the wrapper apart from the arguments after `--`. Route A is simpler and
keeps the wrapper's checks: installs, signatures and profiles.

### Route C: rewriting the APK

`probe-inj.apk` is `probe.apk` with a `classes2.dex` added, then zipaligned and re-signed with
`apksigner`. The app loads the class from the new dex:

```
I SPIKE   : agent loaded by dalvik.system.PathClassLoader[DexPathList[[zip file ".../spike.probe-.../base.apk"]...]] in pid 8593
```

The re-signed APK must keep one key across installs into an instance. A new key fails with
`INSTALL_FAILED_UPDATE_INCOMPATIBLE: ... signatures do not match`; use `--fresh` or a new
`--instance` in that case. Replacing a library class this way means removing it from the app's
dex. Neither dexlib2 nor smali is in `~/.gradle/caches`. The repo already has dex2jar (the
`ApkClassConverter` pipeline), so dex → jar → drop or replace a class → d8 is the in-repo path.
I did not try it, because Route A plus `WearBoot` made it unnecessary.

### `DROIDSIM_VM_OPTIONS`

This variable reaches ART. `DROIDSIM_VM_OPTIONS=-Xbootclasspath/a:...` made the VM print `dalvikvm:
[options] class [argument ...]` usage and exit 1, because ART has no `/a` form. The variable is
usable for real ART flags, but `--set boot_classpath` is the cleaner way to change the classpath.

### How fragile each route is

| Route | Depends on | Risk on `android update` |
| --- | --- | --- |
| `--set` passthrough | an undocumented wrapper flag; the launcher.conf key names `boot_classpath`, `classpath`, `main_class`, `sysprop` | medium: the keys are part of the launcher's documented config format (`docs/USAGE.md` in their tree, unseen), but the wrapper could stop forwarding `--set` |
| Boot classpath append | ART accepting jars after the boot image's jars | low: this is standard ART behaviour |
| `main_class` wrapper | `com.droidsim.Bootstrap.main(String[])` being the entry point | medium: a rename breaks it, and so does a move to a native entry point |
| APK rewrite | APK signing only | low for apksim, but it changes the app under test |

## Q2: sockets from the app process

**Verdict: works.** Loopback TCP and Unix sockets both work, with or without `INTERNET`. There is
one environment caveat about IPv6, below.

Command (the hub stand-in on `127.0.0.1:47001` and `$S/hub.sock`):

```sh
python3 scripts/spikes/apksim/hub_standin.py --port 47001 --unix $S/hub.sock &
$A out/probe-net-inj.apk --headless --instance spk --timeout 25 -- --es hub 127.0.0.1:47001 --es unix $S/hub.sock
```

**Unix socket.** I used `android.net.LocalSocket` with `Namespace.FILESYSTEM`. The full hello and
message exchange works:

```
I SPIKE   : unix: connected to /tmp/.../hub.sock
I SPIKE   : unix: sent hello (160 bytes)
I SPIKE   : unix: received {"type":"hello","from":"robolectric-standin","to":"apksim-sim-unix",...,"reply":true,...}
I SPIKE   : unix: received {"type":"message","from":"robolectric-standin",...,"path":"/spike/ping","data":"cGluZw=="}
I SPIKE   : unix: sent message /spike/pong
```

The hub's side of the same exchange:

```
[unix] <- {"type": "hello", "from": "apksim-sim-unix", "name": "apksim", "package": "spike.probe", ...}
[unix] -> hello(reply) + message /spike/ping
[unix] <- {"type": "message", "from": "apksim-sim-unix", "package": "spike.probe", "path": "/spike/pong", "data": "cG9uZw=="}
```

**TCP.** `java.net.Socket` failed with `SocketException: socket failed: EAFNOSUPPORT`. Libcore
always opens `AF_INET6` sockets, and this container has no IPv6 at all: Python's
`socket.socket(AF_INET6)` fails the same way. Opening the socket by hand works:
`android.system.Os.socket(AF_INET, SOCK_STREAM, 0)` plus `Os.connect`, wrapped in
`FileInputStream`/`FileOutputStream`.

```
E SPIKE   : tcp: FAILED java.net.SocketException: socket failed: EAFNOSUPPORT (Address family not supported by protocol)
I SPIKE   : tcp4: connected to 127.0.0.1:47001 with Os.socket(AF_INET)
I SPIKE   : tcp4: received {"type":"hello",...}
```

On a normal macOS or Linux host with IPv6, plain `java.net.Socket` should work. **Not verified.**
The bus client should use the `AF_INET` path or a Unix socket regardless.

**Without `INTERNET`.** `probe-inj.apk` has no `<uses-permission>` and gets the same result:
`tcp4: connected`, and the hello is answered. apksim enforces no network permission: there is no
`inet` group and no netd. A real device would refuse that call. Code that we inject is ours, so this
is a help here, not a hazard. It does mean apksim will not catch an app that forgot `INTERNET`.

## Q3: cross-app calls

**Verdict: all four are refused locally, by name.** An injected proxy sees every one of them before
droidsim refuses it, and could forward it to the device bus.

Command: `spike.peer` installed into the same instance, then the probe.

```sh
$A install --instance spk out/peer.apk    # Success: spike.peer uid=10000 ...
$A out/probe-net-inj.apk --headless --instance spk --timeout 25 --trace-services
```

| Call | What droidsim logs | App sees |
| --- | --- | --- |
| `bindService(spike.peer/.PeerService)` | `W droidsim-services: bindService spike.peer/spike.peer.PeerService: not the running app (spike.probe); droidsim runs one app per process` | `false` |
| `query(content://spike.peer.provider/x)` | `W droidsim-providers: getContentProvider spike.peer.provider: provider of spike.peer, which isn't running (droidsim runs one app)` | `null` (`E ActivityThread: Failed to find provider info`) |
| `sendBroadcast(spike.PING, pkg=spike.peer)` | `W droidsim-broadcast: spike.peer/.PeerReceiver: not the running app (spike.probe); droidsim runs one app process per VM`, `DROIDSIM-RUN broadcast ... receivers=0` | returns normally, nothing delivered |
| `startActivity(spike.peer/.PeerActivity)` | `W droidsim-atm: startActivity ...: resolves to spike.peer/spike.peer.PeerActivity, outside spike.probe; droidsim runs one app per process`, `DROIDSIM-RUN start-not-resolved` | `ActivityNotFoundException` |

The package manager knows the foreign package: `droidsim-pm: packages: [android,
com.android.webview, spike.peer, spike.probe]`. The refusals are deliberate. `--trace-services`
writes `data/local/tmp/droidsim-services.report`, where each call is recorded as `IMPL`. For
example, `IActivityManager.bindServiceInstance`, `IActivityManager.getContentProvider`,
`IActivityManager.broadcastIntentWithFeature` and `IActivityTaskManager.startActivity` each show 1
or 2 calls with 0 threw.

### Where the refusals live

`dexdump` on `droidsim-bootstrap.jar` (1094 classes, 379 in `com.droidsim.services`) shows where
each refusal string comes from:

| Refusal | Method | Reached from |
| --- | --- | --- |
| service | `com.droidsim.am.ActiveServices.resolve` | `ActiveServices.bindService`, `startService`, `stopService` and `peekService`, which `com.droidsim.services.ActivityService.bindService`, `bindServiceInstance` and `startService` call |
| provider | `com.droidsim.am.AppProviders.getContentProvider` | `ActivityService.getContentProvider` and `getContentProviderExternal` |
| broadcast | `com.droidsim.am.BroadcastQueue.collect` | `BroadcastQueue.enqueue` |
| activity | `com.droidsim.am.ActivityTasks.startActivity` | `ActivityTaskService.startActivity` and `PendingIntents.send` |

How the services are put together:

- **The services are not stubs.** `ActivityService`, `ActivityTaskService` and `ContentService` are
  `final` plain `Object` classes, not AIDL stubs.
  `FakeServiceFactory.newBinder(Class, Object)` wraps each one in a `java.lang.reflect.Proxy`: the
  app's `IActivityManager` is `$Proxy9`.
- **`ServiceRegistry` stands in for the service manager.** It implements `IServiceManager`, is
  installed by reflection into `ServiceManager.sServiceManager` (`ServiceRegistry.install`), and
  keeps a `ConcurrentHashMap` of name to entry. Its public `addService(String, IBinder, boolean,
  int)` puts into that map, so replacing an entry is possible.
- **Replacing an entry alone has no effect.** The app caches its `IActivityManager` in the
  `ActivityManager.IActivityManagerSingleton` singleton once it is attached, so a new entry does not
  reach code that already holds one.

### Intercepting the calls

`Hooks.java` sets the `mInstance` of the `IActivityManagerSingleton` and
`IActivityTaskManagerSingleton` singletons to a `Proxy` over the real interface. `hidden_api = off`
makes the reflection free. The run:

```sh
$A out/probe.apk --headless --instance spk-w --timeout 4 --set "boot_classpath = $BCP:$AJ" \
  --set "boot_classpath_locations = $BCL:$AJ" --set 'sysprop = spike.hooks=1'
```
```
SPIKE   : hooked android.app.ActivityManager.IActivityManagerSingleton ($Proxy9)
SPIKE   : hooked android.app.ActivityTaskManager.IActivityTaskManagerSingleton ($Proxy13)
SPIKE   : bus-forward candidate bindServiceInstance [ApplicationThread@..., BinderProxy@..., Intent { cmp=spike.peer/.PeerService }, null, LoadedApk$ServiceDispatcher$InnerConnection@..., 1, null, spike.probe, 0, ]
SPIKE   : bus-forward candidate getContentProvider [ApplicationThread@..., spike.probe, spike.peer.provider, 0, false, ]
SPIKE   : bus-forward candidate broadcastIntentWithFeature [..., Intent { act=spike.PING pkg=spike.peer }, ...]
SPIKE   : bus-forward startActivity Intent { flg=0x10000000 cmp=spike.peer/.PeerActivity } -> answered START_SUCCESS locally
SPIKE   : startActivity(foreign) returned
```

Each call maps to a sim-device-bus/1 op that the Robolectric side already speaks
(`fixtures/wire/sim-device-bus.jsonl`):

| Call | Bus op |
| --- | --- |
| `bindServiceInstance` | `serviceBind`, with `serviceTransact` carrying Parcel bytes (binder-wire/1) |
| `getContentProvider` | `provider`, returning an `IContentProvider` proxy whose `query`/`insert`/... become `provider` requests |
| `broadcastIntentWithFeature` | `intent`, or `orderedTargets`/`orderedDeliver` for an ordered broadcast |
| `startActivity` | `foreground`, then `activityResult` |
| Incoming calls | an `ActivityThread` receiver for frames that other apps send *to* the apksim app, calling into droidsim's own `ActiveServices` and `BroadcastQueue` for its own package |

The proxy only intercepts and logs. **Not tried:** forwarding any of these over a real bus. Only
`startActivity` was answered locally, and the other three fell through to droidsim's refusal.

## Q4: Wear

### (a) Does a Wear APK launch under `--profile wear`?

**Verdict: works.**

```sh
$A samples/datalayer/watch/build/outputs/apk/debug/datalayer-watch-debug.apk \
  --headless --profile wear --instance wear1 --fresh --timeout 30 --trace-services
$A screenshot --instance wear1 wear1.png
```
```
DROIDSIM-RUN entry component=com.example.pair/ee.schimke.composeai.samples.datalayer.watch.MainActivity how=MAIN/LAUNCHER
DROIDSIM-RUN bound pkg=com.example.pair ... providers=1 onCreate=true bind_ms=75 total_ms=214
W GooglePlayServicesUtil: com.example.pair requires the Google Play Store, but it is missing.
W GoogleApiManager: The service for com.google.android.gms.wearable.internal.zzjg is not available: ConnectionResult{statusCode=SERVICE_INVALID, ...}
DROIDSIM-RUN idle component=... state=RESUMED idle_ms=83
```

The screenshot is 454×454 and reads "Watch: waiting" over a TAP ME button. The display is square,
because the profile does not mask a round screen. With no Play services, the real
`Wearable.getMessageClient(...).addListener` fails quietly (`SERVICE_INVALID`) and the app idles.

### (b) Redirecting `Wearable.*` and `GoogleApiAvailability`

**Verdict: works with caveats.** The boot-classpath route alone is not viable for Play services.
A `main_class` wrapper that prepends a dex to the app's class loader works.

**Attempt 1: the boot classpath with a Play services closure.** This put `wearshim.jar` (our
`Wearable`), then `gms.jar` (play-services-wearable, -base, -basement and -tasks with the original
`Wearable` removed) on the boot classpath. Our class won: the stack showed
`com.google.android.gms.wearable.Wearable.getMessageClient(Wearable.java:17)` called from
`MainActivity.onCreate(MainActivity.kt:33)`, our code called from the app.

It then failed on the closure. The first failure was `NoSuchFieldError: No field API ... in class
Wearable`. After adding `API`, it failed with `NoClassDefFoundError: Class not found using the boot
class loader`. Play services refers to `androidx.fragment` (104 references), `androidx.collection`
(96), `androidx.core` (52) and `androidx.activity` (13). Putting those on the boot classpath would
shadow the app's own, usually newer, androidx. **Rejected.**

**Attempt 2: a `main_class` wrapper that prepends to the app's class loader (works).** `WearBoot`
runs these steps:

1. It runs as `main_class`, with `wearshim.jar` first on `classpath`. Before `Bootstrap` runs, it
   puts a lazy proxy into `ActivityManager.IActivityManagerSingleton`. The proxy resolves the real
   `activity` service on its first call.
2. On the app's `finishAttachApplication` call, the app's `PathClassLoader` exists,
   `Application.onCreate` has run, and no activity has started yet. At that point the proxy prepends
   the shim jar's `dexElements` to the app loader's `DexPathList`. This is the classic hot-fix
   technique.
3. The app's first reference to `com.google.android.gms.wearable.Wearable` then resolves to ours,
   defined by the app's own loader. Ours links against the app's own Play services and androidx.

```sh
$A datalayer-watch-debug.apk --headless --profile wear --instance wear1 --timeout 15 \
  --set "classpath = $WS/wearshim.jar:\${SYSROOT}/system/framework/droidsim-bootstrap.jar" \
  --set 'main_class = spike.wear.WearBoot' \
  --set 'sysprop = spike.hub=127.0.0.1:47001' --set 'sysprop = spike.node=apksim-watch'
```
```
I SPIKE-WEAR: WearBoot: IActivityManager proxy installed before Bootstrap; shim .../wearshim.jar
I SPIKE-WEAR: WearBoot: prepended .../wearshim.jar to com.example.pair's class loader
I SPIKE-WEAR: Data Layer shim for com.example.pair as node apksim-watch, hub 127.0.0.1:47001
I SPIKE-WEAR: -> {"type":"hello","from":"apksim-watch","name":"apksim","package":"com.example.pair",...,"reply":false,...}
I SPIKE-WEAR: <- {"type":"hello","from":"robolectric-standin","to":"apksim-watch",...,"reply":true,...}
I SPIKE-WEAR: <- {"type":"message","from":"robolectric-standin","to":"apksim-watch","package":"com.example.pair","path":"\/spike\/ping","data":"cGluZw=="}
DROIDSIM-RUN idle component=com.example.pair/...watch.MainActivity state=RESUMED idle_ms=66
```

The watch screen read **"Watch got ping"**.

One more problem came up along the way. `MessageClient`'s constructor (`GoogleApi`) registers the
client with `GoogleApiManager`. That manager calls `Api.AbstractClientBuilder.buildClient` on its
`GoogleApiHandler` thread, and the base method throws `UnsupportedOperationException: buildClient
must be implemented`. Our `Wearable.API` therefore builds an inert `Api.Client` (a `Proxy`: connected,
needs no Play services, does nothing). The spike's clients answer every call themselves.

Caveats:

- **This is shadowing, not a perfect copy.** Our `Wearable` replaces the app's, so every static
  member the app links against must exist. The spike has `API` and the `(Context)`/`(Activity)`
  overloads of `getMessageClient` and `getNodeClient`. It leaves out `DataApi`, `MessageApi`,
  `NodeApi`, `CapabilityApi` and `ChannelApi`, and the `WearableOptions` overloads, because javac
  cannot name the nested class of the class that its source replaces. Its data, capability and
  channel clients throw.
- **Timing.** The production version should generate its `Wearable` at the dex level, from the
  app's own copy with the method bodies rewritten. It should also check whether `Wearable` was
  already loaded before `finishAttachApplication`, which happens with a `WearableListenerService`
  or an `Application` that touches it. If so, it should fall back to the APK-rewrite route.
- **Not tried:** replacing `GoogleApiAvailability`. The sample does not call it before the client.
  It takes the same mechanism as `Wearable`: Robolectric's `ShadowGoogleApiAvailability` becomes a
  replacement class that answers `SUCCESS`. A `WearableListenerService` is not bound either. That
  takes one `bindService` call to the app's own service, which droidsim allows within the one app.

### (c) Stretch: a Data Layer message between apksim and a Robolectric peer

**Verdict: works.** The relay was the Python stand-in, not `DataLayerHub` itself.

```sh
python3 scripts/spikes/apksim/hub_standin.py --port 47002 --relay-only &
# watch: apksim, the unmodified datalayer-watch APK, with the shim (as in 4b) on hub 127.0.0.1:47002
$A datalayer-watch-debug.apk --headless --profile wear --instance wear1 --timeout 240 \
  --set "classpath = $WS/wearshim.jar:\${SYSROOT}/system/framework/droidsim-bootstrap.jar" \
  --set 'main_class = spike.wear.WearBoot' --set 'sysprop = spike.hub=127.0.0.1:47002' \
  --set 'sysprop = spike.node=apksim-watch' --set 'sysprop = spike.name=apksim watch' &
# phone: the Robolectric simulator (JDK 21), joining the same hub through DataLayer's own properties
android-simulator datalayer-phone-debug.apk --control stdio \
  --jvm-opt -Dcomposeai.simulator.datalayer.hub=47002 \
  --jvm-opt -Dcomposeai.simulator.datalayer.node=robo-phone \
  --jvm-opt '-Dcomposeai.simulator.datalayer.name=Robolectric phone'
# then on the phone's control channel
{"id":3,"cmd":"tap","text":"TAP ME"}
```

The relay's log:

```
[tcp] <- {"type": "hello", "from": "apksim-watch", "name": "apksim watch", "package": "com.example.pair", ..., "reply": false, ...}
[tcp] <- {"type": "hello", "from": "robo-phone", "name": "Robolectric phone", "package": "com.example.pair", ..., "reply": false, ...}
[tcp] <- {"type": "hello", "from": "apksim-watch", ..., "reply": true, ..., "to": "robo-phone"}
[tcp] <- {"type": "message", "from": "robo-phone", "to": "apksim-watch", "path": "/hello", "data": "aGkgMQ==", "package": "com.example.pair"}
```

On the phone, `Wearable.getNodeClient(...).connectedNodes` listed the apksim watch, and
`sendMessage(node.id, "/hello", "hi 1")` reached it. The phone's control channel answered
`{"id":3,"ok":true,"result":{...,"node":{"cls":"android.widget.Button","text":"TAP ME",...}}}`.
The phone's screen read **"Phone: 1 sent to 1"** and the apksim watch's read **"Watch got hi 1"**.
I handed both screenshots over separately; they are not committed.

Not verified:

- **The real hub.** The relay was the stand-in, not `DataLayerHub`. Its frames come from
  `fixtures/wire/wear-datalayer.jsonl`, and the Robolectric `DataLayer` accepted them unchanged.
- **Watch to phone.** The watch sample only counts its taps, so no message went that way.
- **Data items, assets, channels and RPC requests** (`requestId` / `response`).
- **Running the shim and the bus over a Unix socket.** Q2 shows that Unix sockets work.

## What depends on apksim internals

| Dependency | Where it shows | Likelihood it breaks on `android update` |
| --- | --- | --- |
| `ANDROID_CLI_APKSIM=1` and `android apksim` existing at all | the hidden experimental subcommand | **high**: experimental, and it may be renamed, promoted or removed |
| The wrapper forwarding `--set 'key = value'` | undocumented in `help` and mentioned only in `droidsim.prop` | medium |
| launcher.conf keys: `boot_classpath`, `boot_classpath_locations`, `classpath`, `main_class`, `sysprop` | the generated config's header points to their `docs/` | medium-low: the format is their stable launcher interface |
| `com.droidsim.Bootstrap.main(String[])` as the entry point, with arguments after `--` | `main_class` wrapping | medium |
| The app attaching through `IActivityManager.finishAttachApplication` before its first activity | `WearBoot`'s injection point | low: this is AOSP's `ActivityThread`, and droidsim runs the real one |
| `ActivityManager.IActivityManagerSingleton` and `ActivityTaskManager.IActivityTaskManagerSingleton`; `android.util.Singleton.mInstance` | `Hooks`, `WearBoot` | low: AOSP fields, and `hidden_api = off` today. **Medium** if apksim turns hidden-API enforcement on. |
| `BaseDexClassLoader.pathList` and `DexPathList.dexElements` | the shim's prepend | low: AOSP, and every hot-fix library relies on it |
| `com.droidsim.am.*` refusal methods and the `ServiceRegistry` / `FakeServiceFactory` shape | Q3's analysis (not needed by the hooks, which sit on the app side of the binder proxy) | the hooks do not depend on these; a redesign would only change which calls fall through |
| `DROIDSIM-RUN idle`, `DROIDSIM-RUN bound` lines, `ctl`, `screenshot` | idle detection (already in PR #610) | medium |
| The pack path `~/.android/cli/packs/<version>/apksim` | finding `launcher.conf` to read `boot_classpath` | medium: read it from `$A path <instance>/launcher.conf` rather than hard-coding the path |
| No IPv6 means `java.net.Socket` fails | this container only | an environment issue, not apksim: use `AF_INET` or Unix sockets |

A cheap guard against breakage is a smoke test that launches a probe with `--set main_class` and
asserts that a known log line appears. It belongs to the `apksim` backend's existing smoke tests,
not to every CI run, because the pack is 320 MB.

## Recommended architecture

### (i) apksim as a device-bus peer

1. **The process: one apksim instance per app, as now.** `ApksimBridge` (PR #610) starts it with
   `--set 'classpath = sim-apksim-peer.jar:${SYSROOT}/.../droidsim-bootstrap.jar' --set 'main_class
   = ee.schimke.composeai.simulator.apksim.PeerBoot'`. It also passes `--set 'sysprop =
   composeai.simulator.bus=<port or unix path>'` and the node, package and instance names. Read the
   `classpath` default from the instance's `launcher.conf`, not from a hard-coded path.
2. **`PeerBoot`** is `WearBoot` grown up, and it does two jobs:
   - **Outgoing calls.** It installs app-side proxies for `IActivityManager` and
     `IActivityTaskManager`. A call that names another package becomes a sim-device-bus/1 request:
     `serviceBind`/`serviceTransact`, `provider`, `intent`, `foreground`/`activityResult`. A call for
     the app's own package goes to droidsim unchanged.
   - **Incoming calls.** A bus reader thread posts requests to the app's main looper. It binds the
     app's own services through droidsim's `bindService`, which is allowed within one app, and runs
     `serviceTransact` as `IBinder.transact` with the request's Parcel bytes. It queries the app's
     own providers and delivers `intent`s with `sendBroadcast` to the app's own package.
3. **The client: one bus client in plain Java**, no Kotlin stdlib and no Robolectric. It follows
   `clients/python/android_simulator/devicebus.py` and is tested with
   `clients/python/tests/conformance_peer.py` and `fixtures/wire/sim-device-bus.jsonl`. It uses
   `Os.socket(AF_INET)` or `LocalSocket`, not `java.net.Socket`.
4. **Hub side: no change.** apksim is just another peer with `speaks: ["binder-wire/1"]`.
   binder-wire/1 Parcels are real AOSP Parcels on both ends, so the apksim side has no conversion
   to do.
5. **What stays apksim's own:** windows, input and rendering. The world's clipboard, settings and
   notifications are `worldServices` ops for a later step.

**Effort:** about **2–3 weeks** for one person:

| Work | Estimate |
| --- | --- |
| PeerBoot, the plain-Java bus client and the conformance run | 3–4 days |
| Outgoing service/provider/broadcast/activity forwarding, with an IBinder proxy for bound services and an `IContentProvider` proxy | 5–7 days |
| Incoming dispatch | 3–4 days |
| `ApksimBridge` wiring, a smoke test and docs | 2 days |

The risk is in binder edge cases: `linkToDeath`, oneway calls and file descriptors in Parcels.

### (ii) apksim in a Wear pairing with a Robolectric peer

1. **The hub: reuse `DataLayerHub`.** The CLI's paired launch starts it today. Add an apksim member
   to the pair in `PairedLaunch`, either side, that is started by `ApksimBridge` with the shim and
   `--profile wear` for a watch.
2. **The shim: port `simulator/wearable` instead of the spike's hand-written clients.**
   - `DataLayer.java`, `DataLayerClients.java`, `DataLayerChannels.java`, `ChannelPipes.java` and
     `DataMapJson.java` already speak wear-datalayer/1.
   - Their Robolectric dependencies are small. `RuntimeEnvironment.getApplication()` becomes
     `ActivityThread.currentApplication()`. The `Navigator` binding of `WearableListenerService`
     becomes a same-app `bindService`, which droidsim allows. The System properties become
     sysprops.
   - Build them as a dex jar that links against Play services as `compileOnly`. Put it in front of
     the app's loader as `WearBoot` does, with a generated `Wearable` and a replacement
     `GoogleApiAvailability` / `GooglePlayServicesUtilLight` answering `SUCCESS`, as the Robolectric
     shadows do now.
3. **Generate the replacement classes at the dex level** from the app's own copies. Keep every
   field and overload, and rewrite only the method bodies, using the dex2jar step that
   `ApkClassConverter` already has. That avoids the spike's missing `WearableOptions` overloads and
   `*Api` fields.
4. **Fallback when `Wearable` is loaded before `finishAttachApplication`:** rewrite the APK (Q1
   Route C) with the same generated classes.

**Effort:** about **1.5–2 weeks**:

| Work | Estimate |
| --- | --- |
| Port the wearable module off Robolectric and dex it | 3–4 days |
| Generated replacements and `GoogleApiAvailability` | 2–3 days |
| `PairedLaunch` with an apksim member, an end-to-end test with the datalayer samples (both directions, data items and assets) and docs | 3 days |

It is cheaper than (i) because it needs no binder forwarding, and the wire format and both peers'
logic already exist.

## Not verified

- **Other hosts.** I did not try macOS arm64, or any host with IPv6, where `java.net.Socket` may
  just work.
- **`DataLayerHub` itself.** I used only the Python relay.
- **Forwarding over the device bus.** None of Q3's four calls was forwarded; the proxy only logs
  them.
- **The APK-rewrite route that replaces a library class.** dex2jar or dexlib2 was not exercised.
- **`GoogleApiAvailability` replacement, `WearableListenerService` binding, data items, assets,
  channels and RPC.**
- **Watch-to-phone messages.**
- **Several instances.** I did not run two apksim instances on one bus at once.
- **Speed.** Each `android apksim` call is about half a second, according to PR #610's notes; I
  did not re-measure it. A launch took about 0.5 s from engine start to `idle` for the small
  probes.
