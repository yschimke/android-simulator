# Debug tools sample

An OkHttp 5 app with the debug tools apps ship in their debug builds, to check they run in the
simulator next to its own [network inspector](../../docs/SIMULATOR.md#inspecting-traffic):

- [Chucker](https://github.com/ChuckerTeam/chucker) 4.4: its interceptor, its notification and
  its own transaction screens (`Chucker.getLaunchIntent`);
- OkHttp's `HttpLoggingInterceptor` at `BODY`, into logcat;
- [LeakCanary](https://square.github.io/leakcanary/) 2.14 (`debugImplementation`);
- StrictMode, every thread and VM check, logging.

One screen: a URL field, **Get**, **Post** (with an `Authorization` header both tools redact),
**Chucker** and **Leak** (an activity that stores itself in a static field and finishes).

```sh
./gradlew :samples:debug-tools:assembleDebug :simulator-cli:installDist
python3 -m http.server 8765 &   # anything answering on the default URL, http://127.0.0.1:8765/hello
S=simulator/cli/build/install/android-simulator/bin/android-simulator
$S start samples/debug-tools/build/outputs/apk/debug/debug-tools-debug.apk --inspect-network
$S cmd '{"cmd":"permissions","grant":["android.permission.POST_NOTIFICATIONS"]}'
$S cmd tap --text GET          # the buttons are all caps, as the platform theme draws them
$S cmd tap --text POST
$S cmd notifications           # Chucker's "Recording HTTP activity"
$S cmd '{"cmd":"notification","key":"1138","op":"tap"}'   # opens Chucker's list
$S cmd tap --text "POST /hello" && $S cmd tap --text REQUEST
$S cmd http                    # the simulator's inspector saw the same exchanges
$S logs | grep -E 'OkHttp|StrictMode|LeakCanary'
$S stop
```

## What to expect

| Tool | In the simulator |
|---|---|
| Chucker | Records every call. Its notification is posted but `hiddenBecause: POST_NOTIFICATIONS denied` until the permission is granted, as on a device. Its list, transaction overview, request and response tabs all render; `Authorization` shows as `**`. |
| `HttpLoggingInterceptor` | Each request and response, headers and body, in logcat under `OkHttp`; `Authorization: ██`. |
| Network inspector | Hooks OkHttp 5.5.1 beside both interceptors, which run first: `http` lists the same exchanges, with `Authorization` as `<redacted>`. |
| StrictMode | Logs a real finding: `OkHttpClient`'s constructor builds an `SSLContext` on the main thread (`CustomViolation: newSSLContext`). |
| LeakCanary | Installs and watches destroyed activities, fragments and view models, but never dumps the heap: `LeakCanary is currently disabled: test class org.junit.Test was found in classpath`. The simulator's JUnit is visible to the app, and Robolectric's `ShadowDebug` has no `dumpHprofData` to dump with, so no leak is reported. |

Python's `http.server` answers `POST` with 501; the first POST also fails once with `unexpected end
of stream` on the reused HTTP/1.0 connection before OkHttp retries it. Both are the server's doing.
