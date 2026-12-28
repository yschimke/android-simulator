# Watch Face Push for apksim

The watch's side of `androidx.wear.watchfacepush`, with which an app installs watch faces on a watch, updates them and
makes one the watch's. apksim has none of its own.

`android-simulator APP.apk --backend aglose` loads it by itself for an app with the permission
`com.google.wear.permission.PUSH_WATCH_FACES`, on an apksim that has the hook it needs. By hand:

```sh
./gradlew :simulator-apksim-plugin-watch-face-push:jar :simulator-apksim-plugin-wff-runtime:jar
apksim --device watch --plugin watch-face-push.jar --plugin wff-runtime.jar --control 7400 APP.apk
# then: facepush   ->   1 of 1: slot-1 PACKAGE 3 active
```

| Option | |
| --- | --- |
| `--plugin-opt watch-face-push.slots=N` | How many faces the app may have, 1 by default |
| `--plugin-opt watch-face-push.token=reject` | Refuses every validation token |

**How it works.** The plugin has the Wear SDK's `WatchFacePushManager` with the classes of its answers, and
`Sdk.getWearManager` gives an app that one (`addWearManager`). A face that is active is shown by apksim's own
`watchface show` (`command`), so any runtime for the Watch Face Format draws it: here the simulator's, the
[`wff-runtime`](../wff-runtime/README.md) plugin. That one takes a face compiled. `FaceCompiler` runs the compiler,
compose-preview's `lib-rcjvm`, for each face that the app installs, or takes a `compiled-manifest.json` in the APK.
Without either, all calls work and the log says that the face is not shown.

**What it checks**, as the errors of the library: an unknown slot, no slot left, an APK that is no face, one with code,
a package that is not `<app>.watchfacepush.<name>`, and a token that is empty or begins with `invalid`. An app may make
a face the watch's once per run.

**What is not done**
- A token is not verified, so one for another APK is taken.
- Pushed faces are gone when the app ends, also with its data kept.
- The permissions are not checked: a call without them works here.
- The app's other processes (`android:process`) have no Watch Face Push.
- `watchface op:push`, `pushed` and `removePush` are for Robolectric only.
- Not compared with a watch.

`check.sh OUT_DIR` has [`samples/facepush`](../../../samples/facepush) go through every call and error, and looks at the
colour of the face on the watch before and after an update. The faces are the flavors of `samples/pushedface`, and
`compiled/` is what `ApkDwfCompilerMain --apk FACE.apk` makes of them: make it again when their XML changes.
