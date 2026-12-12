# The device's world: system services over the bus

**Status:** first slice. `:simulator-world` serves `thermalservice` (`IThermalService`) from a
process of its own; an app's `PowerManager` reads the device's thermal status and headroom from it
and hears its changes. It also keeps the device's notifications (`NotificationService`), which
each app posts to over the bus ops of `sim-sysui/1` rather than a binder interface
([`SIMULATOR_SYSUI_WORLD.md`](SIMULATOR_SYSUI_WORLD.md)), and that the shade of whichever app is on
screen lists, each app's drawn by that app. Every launch starts one per device (below);
`--no-world` launches none.

## Why

Each app runs in a simulator JVM of its own. What a device keeps in `system_server` (thermal status,
notifications, alarms, package state, the clock) is today simulated inside each app's JVM, by
Robolectric's shadows and this repository's own, so two apps on one device can disagree, and
whatever a device-wide state needs is plumbed between JVMs case by case (`DataLayerHub`,
`DeviceBus`, `DeviceSettings`, `DeviceClipboard`).

The world is the one place that state lives: a node on the device bus, at address `android` (the
package `system_server` runs as), that serves system services to every app's simulator, as
`system_server` serves a device's processes. It follows the design principle in
[`SIMULATOR.md`](../SIMULATOR.md#design-principle-system-services-and-process-boundaries-first):
services and process boundaries first, so the framework's own manager code runs unchanged.

## How a call crosses

```
app's simulator JVM (Robolectric)                         world (plain JVM, no Android)
 PowerManager.getCurrentThermalStatus()
  └ IThermalService.Stub.Proxy                              World
     └ transact(8, data, reply)                              └ ThermalService.onTransact(8, …)
        └ BinderParcels.Peer ──── device bus (DataLayerHub) ───► reads ["i",0]["s","android.os.IThermalService"]
                          ◄──── {"handled":true,"items":[["i",0],["i",3]]}
```

1. `WorldServices.install` asks the world for its services (`worldServices` op) and puts each one's
   binder, a `BinderParcels.Peer`, in Robolectric's `ServiceManager` entry for its name
   (`BinderService.cachedBinder`). Robolectric's own entry is a local binder around a delegating
   proxy, so calls through it never become parcels; this one is remote, so `Stub.asInterface` makes
   the real `Proxy` and every call writes a parcel and `transact`s.
2. `Peer.onTransact` sends the call as the bus op every binder call between apps already uses,
   `binderTransact`, with the parcel as **typed items** (`ParcelItems`) rather than Robolectric's
   marshalled bytes.
3. The world reads the items positionally, as an AIDL stub reads a parcel, runs the call and answers
   with items. An exception crosses as the binder carries one (`writeException`: its `EX_` code,
   message and an empty stack-trace header), so the caller's `readException` throws it again.
4. A binder in the parcel (a listener) crosses as a reference, `{"owner", "life", "id"}`, exported
   by `BinderParcels` like any other. The world calls it back with `binderTransact` to its owner,
   oneway for listeners, and the app runs it on a binder thread as calls between apps already run,
   with the system uid as the caller.

When an app's simulator leaves the bus (the hub's `bye`), each service drops what it registered
(`WorldService.onGone`), as `system_server` does on a binder death.

## binder-wire/1: parcels as typed items

Robolectric's `Parcel` keeps each written value as a typed item, not as bytes, and its `marshall()`
is Java serialization of those items, which only a JVM can read. The items themselves are exactly
what an AIDL reader needs, in order and typed, so they cross as they are:

| Item | JSON | Written by |
|---|---|---|
| int | `["i", 7]` | `writeInt`, `writeBoolean`, lengths and null markers |
| long | `["l", 7]` | `writeLong` |
| float | `["f", 0.5]` | `writeFloat` (`"NaN"`, `"Infinity"`, `"-Infinity"` as strings) |
| double | `["d", 0.5]` | `writeDouble` (the same) |
| string | `["s", "x"]`, `["s", null]` | `writeString` |
| bytes | `["b", "<base64>"]` | a byte array's bytes, after its length's `i` |
| binder | `["o", {"owner","life","id"}]`, `["o", null]` | `writeStrongBinder` |
| gap | `["z", 8]` | bytes never written, read as zeros |

The interface token is `["i", 0]` (the strict-mode policy) then `["s", descriptor]`; a reader skips
any ints before the descriptor, so it also reads a token with a device's extra header ints.

This is the language-neutral point of the design: a world needs no Android, no Robolectric and no
JVM. `:simulator-world` is plain Kotlin on kotlinx-serialization; a world in Rust (or WebAssembly,
in a browser) would read and write the same arrays.

## Writing a service

A `WorldService` names its `ServiceManager` name and AIDL descriptor and handles transaction codes:

```kotlin
override fun onTransact(code: Int, data: ParcelReader, reply: ParcelWriter, call: WorldCall): Boolean {
  data.enforceInterface(DESCRIPTOR)
  when (code) {
    GET_CURRENT_THERMAL_STATUS -> reply.writeNoException().writeInt(status)
    …
  }
  return true
}
```

Transaction codes are the AIDL methods in declaration order from `FIRST_CALL_TRANSACTION`, for the
API level the simulator runs. Hidden interfaces change between levels; a service states the range it
was written for (`ThermalService`: 29–36, which only appended methods) and answers a code it does
not know with `UnsupportedOperationException`. A descriptor the platform does not have is skipped
at install.

Where Robolectric shadows the *manager* method itself, the binder is never reached: a simulator
shadow sends that method back to the framework's code while the world serves the service
(`SimulatorShadowPowerManager` for `getCurrentThermalStatus` and the listener methods).

## Launching it

Every launch gives each of its devices a bus (a `DataLayerHub`) and starts that device's world on
it (`DeviceWorld`: thermal, notifications, pending intents, battery, network and clock, and a pair's
notification bridge), in the CLI's own JVM, before any app joins. Each simulator gets the bus and
`composeai.simulator.world=true` (`sim-launch/1`'s `bus.world`), and logs
`world: serving [thermalservice]` once it has installed the world's services. A lone app keeps its
plain launch, every mode of it (window, control channel, scenario, desktop, browser host), with a
bus of its own on which it is the only app. An instrumented run (`--android-test`, `--instrument`)
takes no world, so a test's device is its own. `--no-world` launches no world: a lone app then has
no bus, and a device of several apps keeps its bus with no world on it.

## Cost

`./gradlew :simulator-core:worldBenchmark` (`WorldBenchmark`, left out of `robolectricTest`) times
`PowerManager.getCurrentThermalStatus()` answered by the shadow in the app's JVM, then by the world
over a loopback bus, and a status the world sets reaching the app's listener. `-Pbenchmark.calls`,
`-Pbenchmark.warmup` and `-Pbenchmark.callbacks` change the counts. On a 4-core 2.1 GHz Xeon
container, Java 17, SDK 34 (two runs agree within about 10%):

| Path | Calls | Median µs | p90 µs | p99 µs | Mean µs |
|---|---:|---:|---:|---:|---:|
| in-process (shadow) | 10000 | 0.2 | 0.6 | 0.7 | 0.3 |
| world (binder-wire/1) | 10000 | 134 | 180 | 290 | 140 |
| world callback (set → listener) | 500 | 146 | 342 | 3886 | 358 |

A world call costs about 130 µs, roughly 500 times the in-process path, and a device's own binder
call is in the tens of µs. That is cheap for state an app reads now and then (thermal status,
notifications, alarms) and too dear for a call made every frame, which should stay in the app's JVM.
Most of it is the JSON frame and its two loopback hops through the hub. The callback's tail is the
main looper being idled while it waits.

## Next

- **Earlier install.** `Session` installs the world's services once the app joins the bus, after
  `Application.onCreate`. The app context's `PowerManager` is pointed at the world then, and the
  thermal listeners the app registered while starting move to it. Another manager made before the
  install (an activity's) keeps its local service. The install should move before
  `Application.onCreate` (`DeviceBus.joinEarly`).
- **Sandboxes.** A sandboxed device reaches its bus over a Unix socket; the world joins the same
  way (`World.connect` takes the path), or runs in a JVM of its own inside the sandbox.
- **Control.** `thermal` (and each later service's state) as control-channel commands and
  `--state` sections, answered by the world, so one setting reaches every app on the device.
- **More services.** Ones whose state is device-wide and whose managers Robolectric leaves to the
  binder first: notifications (`INotificationManager`), alarms, `IPackageManager` queries across
  apps, display and device state.
- **Parcelables.** A service returning a parcelable (`Temperature[]`) writes its fields as items in
  the order its `writeToParcel` does; a small per-type writer, or AIDL-generated ones.
- **File descriptors.** `ParcelFileDescriptor` crosses as a path between apps today; the world needs
  the same.
