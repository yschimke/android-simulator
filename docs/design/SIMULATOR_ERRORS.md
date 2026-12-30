# The run's error report

**Status:** first slice. The `errors` command, the end-of-run summary, and the reporters listed
below.

## Why

When an app misbehaves in the simulator, the cause is usually something the simulator said no to,
quietly. On Alto's Odyssey, for example, it took a debugger and a traced `libdl.so` to find that:

- glibc refused Wwise's `dlopen("libaaudio.so", 0)` as an invalid mode;
- OpenSL ES refused an engine;
- `AudioManager.getProperty` had no output sample rate.

Each refusal was an ordinary return value that the app handled by carrying on without sound.
Each would have been one line in a list of what failed.

This report is that list. It is kept for the whole run. Each distinct error is one entry with a
count, so a fix can start from the report rather than from a log.

## What it holds

An entry is a `source`, an `area` and a `message`; the same three again only add to its `count`.

| `source` | What | Printed when first seen |
| --- | --- | --- |
| `simulator` | What the simulator refused, or failed to do, for the app: a library that would not load, an API with nothing behind it, a stand-in saying no | yes, as `android-simulator: <area>: <message>` |
| `network` | A host the app could not resolve or reach, on the host's real network | yes |
| `app` | The app's own error and fatal logs (Java's `android.util.Log` and native code's `__android_log_print`) and its uncaught exceptions | no: the app's log line is already there |

A connection that the simulated network refuses on purpose (offline, a blocked host) is not an
error. Neither is a `dlopen` with `RTLD_NOLOAD`, which only asks whether a library is already
loaded.

## Reading it

- **`errors`** (`op`: `list`, the default, or `clear`; `max`?) returns:
  - `errors`: the entries, the simulator's first, then the network's, then the app's;
  - `counts` per source;
  - `dropped`: how many distinct errors were not kept once the cap was reached;
  - `summary`: the report's lines for a person.

  `clear` starts the report again, for example between two steps of a scenario.
- **At the end of the run**, the session prints the summary to stderr when there was anything to
  report:

  ```
  android-simulator: errors this run: 3 simulator, 1 network, 2 app
    [simulator] dlopen: libvulkan.so: cannot open shared object file: No such file or directory
    [simulator] audio: OpenSL ES has no output here: slCreateEngine answered SL_RESULT_FEATURE_UNSUPPORTED (AAudio, libaaudio.so, plays)
    [simulator] AudioManager: getProperty(android.media.property.SUPPORT_SPEAKER_NEAR_ULTRASOUND) has no value here
    [network] getaddrinfo: news.example.com: Name or service not known
    [app] Unity: Curl error 56: CONNECT tunnel failed, response 403 (×2)
    [app] Unity: [GDPR] isgdpr failed: Failed to receive data
  ```

## System services nothing answers

Some refusals are not errors anyone reports: they are a system service answering null, zero or
false because nothing is behind it. Robolectric's `ServiceManager` holds a binder for each system
service it knows, and for most the interface is an empty proxy. A shadow of the manager class
usually answers first. Where none does, the framework's own manager code calls the proxy and
carries on with the default.

`ServiceStubs` counts those calls. `SimulatorShadowServiceManager` tells it each service
`ServiceManager` hands out, and the first time it puts a recording proxy in front of the empty
one. A call the empty proxy answers is counted by service, interface and method, then made as
before. A call that one of Robolectric's delegate objects answers is not counted, and a service
the simulator serves itself (`mount`, the world's, the car's) is left alone.

- **`serviceStubs`** (`op`: `list`, the default, or `clear`; `max`?) returns:
  - `stubs`: each method once, the most called first, with `service`, `interface`, `method`,
    `returns` (the return type, so a `void` notification reads differently from a value) and
    `count`;
  - `methods` and `calls` in total, and `services`: how many such services the app has asked for;
  - `truncated`, when `max` cut the list.
- **In a triage report** ([`apk_triage.py`](SIMULATOR_TRIAGE.md)): a "System services nothing
  answered" section, with the same table.

On `samples/debug-tools`, after three taps:

| service | interface | method | returns | count |
| --- | --- | --- | --- | --- |
| voiceinteraction | com.android.internal.app.IVoiceInteractionManagerService | notifyActivityEventChanged | void | 2 |
| textservices | com.android.internal.textservice.ITextServicesManager | getCurrentSpellCheckerSubtype | SpellCheckerSubtype | 2 |
| window | android.view.IWindowManager | hasNavigationBar | boolean | 1 |
| input_method | com.android.internal.view.IInputMethodManager | addClient | void | 1 |

It is a list of candidates, not of bugs. A `void` is usually a notification the simulator has no
use for. A value is worth a look when the app's behaviour could depend on it: here the simulator
says there is no navigation bar and no spell checker.

The cost is one map lookup and one counter per stubbed call (tens of nanoseconds), and nothing for
a service the app never asks for. Entries do not go into the error report or the end-of-run
summary: most are harmless, and they would bury the refusals above.

What it does not see:

- a binder the framework reaches without `ServiceManager`: Robolectric hands out
  `IActivityManager`, `IWindowSession` and `IDisplayManager` itself;
- a service `ServiceManager` does not have, whose manager is null;
- a shadow that answers, but with a default of its own.

## Where errors come from

Java code reports to `ErrorReport`, in `ee.schimke.composeai.simulator.errors`. That package is
outside Robolectric's sandbox, so the launcher, the sandbox and the shadows share one copy.

Native code includes `host-natives/bionic/report.h` and calls `report_error(source, area, format,
…)`. That finds `android_simulator_report` in `libbionicloader.so` by name: the loader makes itself
global when it loads, before any other stand-in. The loader keeps the native entries and prints a
simulator error the first time. `SoLoaderHost.nativeErrors` hands the native entries to
`ErrorReport`, which merges them with its own.

`report.h` calls only functions that are glibc's inside the bionic `libc.so` stand-in too (`dlsym`,
`vsnprintf`, `write`). That matters because the stand-in exports its own `dlopen` and `fprintf`.

The reporters so far:

| Where | `source` / `area` | What |
| --- | --- | --- |
| `libc.so`'s `dlopen` | simulator / `dlopen` | A library that did not load, with glibc's reason. It is asked again after the report reads `dlerror`, so the app's own `dlerror` still has it. |
| `libc.so`'s `getaddrinfo` | network / `getaddrinfo` | A host native code could not resolve. |
| `libOpenSLES.so` | simulator / `audio` | `slCreateEngine`'s refusal. |
| `libaaudio.so` | simulator / `audio` | An input stream, which it does not have. |
| `libEGL.so` | simulator / `egl` | Native OpenGL ES with no GPU, and why. |
| `liblog.so` | app / the log's tag | Error and fatal logs from native code. |
| `SoLoaderHost` | simulator / `native library` | A stand-in or an APK library that would not load. |
| `SimulatorShadowAudioManager` | simulator / `AudioManager` | A `getProperty` with no value. |
| `GatedSocketImpl` | network / `connect` | A Java socket's failed connect, with the host and address. |
| `RefusedSignIn` | simulator / `sign-in` | An app's server that answered 401 or 403 to the simulated sign-in's unsigned token, and what it said. |
| `ShadowLog`, at read time | app / the log's tag | Error and assert logs from Java. |
| The default uncaught-exception handler | app / `uncaught` | An uncaught exception and its thread. |

## Next

- **More of the simulator's refusals.** Many shadows and stand-ins still answer with a quiet
  default. Each is worth an entry when an app's behaviour depends on it. `serviceStubs` lists the
  system services' ones; the rest are still candidates:
  - Robolectric's `ShadowLinux`;
  - `AppSearchSessions` (Icing cannot load here);
  - libandroid's stubbed functions;
  - an import that `BionicLibraries` found nothing defines. The CLI warns about those at startup
    and could hand them to the report instead.
- **The binders `serviceStubs` misses.** The proxies Robolectric makes outside `ServiceManager`
  (`ReflectionHelpers.createNullProxy` in its shadows), and lookups of a service that is not
  there.
- **Native connects.** curl and other native clients connect without blocking and read the result
  with `getsockopt(SO_ERROR)`. Reporting those failures needs the address remembered from the
  `connect`.
- **An `error` event.** Stream each new entry, as `logcat follow` does, for a viewer or an agent
  that wants to stop at the first one.
- **`check`.** Fail a scenario on a new `simulator` entry, so that a sample that worked cannot
  start quietly falling back.
