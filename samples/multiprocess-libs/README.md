# Multi-process app, with libraries

One app, `com.example.libs`, of two processes, whose libraries decide what runs in which:
androidx.startup, WorkManager, `ProcessLifecycleOwner` and multi-process DataStore. Its `RemoteProbe`
provider, `RemoteService` and `RemoteActivity` are declared in `android:process=":remote"`;
`AnyProcessProvider` is in the default process with `android:multiprocess="true"`. Its Run button
checks, from the default process, what a device does, each logged as `PASS` or `FAIL` under the tag
`Libs`, ending with `DONE libs <passed>/<total>`:

| Check | What a device does |
| --- | --- |
| startup: initializer ran once here, before `Application.onCreate` | `InitializationProvider` is in the default process, so its initializers run there, before the application |
| startup: initializer did not run in :remote, not eagerly initialized there | a provider of another process is not created in `:remote` |
| startup: lazy `initializeComponent` in :remote | `AppInitializer` initializes on demand in any process |
| :remote's own provider created before its `Application.onCreate` | each process installs its own providers first |
| WorkManager: initialized here, not in :remote | its initializer is androidx.startup's; `getInstance` throws `IllegalStateException` in `:remote` |
| ProcessLifecycleOwner: started here, `INITIALIZED` in :remote | likewise |
| a provider call runs on a binder thread | here (a local provider: the caller's thread) and in `:remote` (a binder thread, not its main one) |
| `android:multiprocess` provider | created in the process that asks it, `:remote` included |
| runtime receiver in :remote | a `RECEIVER_NOT_EXPORTED` receiver of `:remote`'s hears this process's broadcast to the package |
| ContentObserver here | hears `:remote`'s provider's `notifyChange` |
| DataStore | a `MultiProcessDataStoreFactory` store written in one process is read in the other |
| an activity declared in :remote runs there | `RemoteActivity` reports `com.example.libs:remote` |
| Back from it returns here | it finishes at once, and `MainActivity`, whose task it was in, resumes |

`RemoteScreenActivity`, also in `:remote`, stays on screen and says where it runs. Started with the
`startActivity` command, the screenshot, hierarchy and Back commands to `phone` go to `:remote`
while it shows:

```
→ {"id":3,"cmd":"startActivity","intent":{"component":"com.example.libs/.RemoteScreenActivity"}}
→ {"id":4,"cmd":"hierarchy","flat":true}     (once phone/com.example.libs:remote reports foreground)
```

```
./gradlew :samples:multiprocess-libs:assembleDebug
android-simulator samples/multiprocess-libs/build/outputs/apk/debug/multiprocess-libs-debug.apk --control stdio
→ {"id":1,"cmd":"tap","text":"RUN"}
→ {"id":2,"cmd":"logcat","op":"dump","filters":{"Libs":"V"},"default":"S"}
```
