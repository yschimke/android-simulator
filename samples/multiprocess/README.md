# Multi-process app

One app, `com.example.multi`, whose `RemoteService`, `RemoteProvider` and `RemoteReceiver` run in
`android:process=":remote"`, and whose `MainActivity` runs in the default process. Its Run button
checks, from the default process, what a device guarantees across them, each logged as `PASS` or
`FAIL` under the tag `Multi`, ending with `DONE remote <passed>/<total>`:

| Check | What a device does |
| --- | --- |
| main process name | `Application.getProcessName()` is the package in the default process |
| provider in :remote | the provider answers from `com.example.multi:remote`, with another pid, its own statics and one `Application.onCreate()` |
| service is a proxy, not the object | `Stub.asInterface` of another process's binder is a proxy |
| service process name, pid differs | the service runs in `:remote`, in a process of its own |
| statics are per process | a static set in the default process is unset in `:remote` |
| an in argument is copied | an AIDL `in` argument the service changes is not the caller's |
| Application.onCreate in each process | both processes ran it |
| a PendingIntent from :remote read in Application.onCreate | one of `:remote`'s PendingIntents, in a provider's answer, read before the default process serves |
| a provider in :remote answers Application.onCreate | the default process's `Application.onCreate()` calls `:remote`'s provider and gets its answer |
| a service started from Application.onCreate runs in its process | the default process's `Application.onCreate()` starts a `:remote` service, which starts `:remote` and runs there |
| files directory shared | both processes open the app's one data directory |
| running processes | `getRunningAppProcesses()` lists both |
| receiver in :remote | an explicit broadcast to the receiver runs in `:remote` |

Its Kill remote button then has the `:remote` service kill its own process
(`Process.killProcess(myPid())`), and checks what the default process hears, ending with `DONE kill
<passed>/<total>`: `binderDied` on the service's binder, `onServiceDisconnected`, the connection
(`BIND_AUTO_CREATE`) bound again to a new `:remote` with another pid, and the provider answering from
that one. A second binding, delivered inline, is bound again too; a third, which unbinds in
`onServiceDisconnected`, is not; and the dead process's binder stays dead (`isBinderAlive()` false,
a call throws).

Its `SharedService` and `SharedProvider`, exported in `:remote`, are what the interop client's
Remote app checks call when the interop e2e run installs this app beside the pair. The app is
signed with a key of its own (`other-signer.keystore`), so the vault's signature permission is
refused to it.

It is the fixture for `AppSimulatorLauncherTest`'s multi-process run:

```
./gradlew :samples:multiprocess:assembleDebug
cp samples/multiprocess/build/outputs/apk/debug/multiprocess-debug.apk "$APP_SIMULATOR_E2E_DIR/multiprocess.apk"
```

Or run it and tap Run:

```
android-simulator samples/multiprocess/build/outputs/apk/debug/multiprocess-debug.apk --control stdio
→ {"id":1,"cmd":"tap","text":"Run"}
→ {"id":2,"cmd":"logcat","op":"dump","filters":{"Multi":"V"},"default":"S"}
```

With `--one-process` every component runs in the default process, and most checks fail, as they
did before the simulator ran an app's processes apart.
