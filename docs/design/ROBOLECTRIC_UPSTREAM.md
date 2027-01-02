# Robolectric gaps found running third-party launchers

Found while running F-Droid launchers (KISS, Fossify Launcher, Olauncher, Discreet Launcher,
TinyBit Launcher, Kvaesitso) as the simulator's home app (`--home`). Each is, or was, worked around in
android-simulator; each would ideally be fixed in Robolectric (found on 4.18.1, SDK 36), where every
Robolectric user gets the fix. Ordered by how likely an upstream fix is to be accepted.

## Bugs: Robolectric differs from every device

### 1. `Display.getSupportedModes()` is empty on the default display

- **Seen in:** Olauncher. `MainActivity.onCreate` picks the highest refresh rate with
  `display.supportedModes.maxOf { it.refreshRate }` and throws `NoSuchElementException`.
- **Device behaviour:** every display reports at least one `Display.Mode`: the panel's size at its
  refresh rate.
- **Robolectric:** `ShadowDisplayManager` creates the default display's `DisplayInfo` with no
  `supportedModes`. A test only gets one if it calls `ShadowDisplayManager.setSupportedModes`.
- **Suggested fix:** seed the default display, and each display `addDisplay` creates, with one mode
  of its real size at `getRefreshRate()` (60 Hz). Also update that mode on `changeDisplay`.
- **Fixed in 4.19:** every display reports a mode of its size and refresh rate, so the workaround
  here is gone.

### 2. `Environment.isExternalStorageManager()` throws `ArrayIndexOutOfBoundsException`

- **Seen in:** Kvaesitso, at startup in `PermissionsManagerImpl.checkPermissionOnce`.
- **Device behaviour:** `UserEnvironment.getExternalDirs()` always holds the primary shared volume,
  and `isExternalStorageManager()` reads `getExternalDirs()[0]`.
- **Robolectric:** `ShadowEnvironment.getExternalStorageDirectory()` returns a directory, but
  `ShadowUserEnvironment.getExternalDirs()` returns `externalDirs`, which stays empty unless a test
  calls `addExternalDir`. The two views of the same storage disagree.
- **Suggested fix:** when `externalDirs` is empty, have `getExternalDirs()` return
  `getExternalStorageDirectory()`; or add the primary volume when the environment resets.
- **Fixed in 4.19:** `ShadowEnvironment.isExternalStorageManager()` checks the external storage
  directory. `getExternalDirs()` itself is still empty.
- **Workaround here:** `SimulatorTestEnvironment.primaryVolume` adds the external storage
  directory to `externalDirs` by reflection.

### 3. `LauncherApps` doesn't see the package manager, and can't start anything

- **Seen in:** KISS and Kvaesitso, which both show no apps. KISS enumerates them with
  `LauncherApps.getActivityList(null, user)` and launches with `startMainActivity`. Kvaesitso first
  asks `getProfiles()` and `getLauncherUserInfo(user)` (API 35), and checks
  `hasShortcutHostPermission()`.
- **Device behaviour:** `getActivityList` returns every activity that handles `MAIN`/`LAUNCHER`.
  `startMainActivity` starts one in a new task. `resolveActivity`, `isPackageEnabled` and
  `isActivityEnabled` agree with `PackageManager`.
- **Robolectric:** `ShadowLauncherApps` answers only from what a test added
  (`addActivity`, `addEnabledPackage`, `setActivityEnabled`). Nothing comes from the
  `ShadowPackageManager` state that `queryIntentActivities` already uses. `startMainActivity`,
  `startAppDetailsActivity`'s intent, `resolveActivity`, `getProfiles` and `getLauncherUserInfo`
  aren't shadowed at all, so they reach the real `ILauncherApps` service, which is null.
  `hasShortcutHostPermission` is false unless a test sets it, even for the `ROLE_HOME` holder.
- **Suggested fix:** when a test hasn't added activities, fall back to `queryIntentActivities`.
  Build `LauncherActivityInfo` through `LauncherActivityInfoInternal` (API 31+). Make
  `startMainActivity` call `context.startActivity` with `NEW_TASK | RESET_TASK_IF_NEEDED`, so
  `ShadowApplication.getNextStartedActivity` records it. Make `getProfiles` return
  `UserManager.getUserProfiles()`, and `getLauncherUserInfo` return the system user's info.
- **Workaround here:** `SimulatorShadowLauncherApps` extends `ShadowLauncherApps`.

### 4. `UserManager.isUserUnlocked(UserHandle)` says the current user is locked

- **Seen in:** Kvaesitso. It loads apps only for unlocked profiles, so it loaded none.
- **Device behaviour:** the foreground user is running and unlocked.
  `isUserUnlocked(Process.myUserHandle())` and `isUserUnlocked()` agree.
- **Robolectric:** `isUserUnlocked()` reads `userUnlocked` (true by default), while
  `isUserUnlocked(UserHandle)` reads the per-user `userState` map. That map is empty by default, so
  the same user is unlocked by one call and locked by the other.
- **Suggested fix:** start the default user in `STATE_RUNNING_UNLOCKED`, or fall back to
  `userUnlocked` when the user has no explicit state.
- **Workaround here:** `SimulatorTestEnvironment.userUnlocked` calls `setUserState`.

## Missing defaults: debatable as bugs, but they crash real apps

### 5. `Settings.Secure.DEFAULT_INPUT_METHOD` is unset

- **Seen in:** KISS. `MainActivity.onResume` does
  `Settings.Secure.getString(…, "default_input_method").toLowerCase()` and throws an NPE.
- **Device behaviour:** a keyboard is always chosen, so `default_input_method` and
  `enabled_input_methods` are set.
- **Suggested fix:** seed both settings, for example with
  `com.android.inputmethod.latin/.LatinIME`. Better still, use whatever `ShadowInputMethodManager`
  reports as its input method list.
- **Workaround here:** `SimulatorTestEnvironment.inputMethod`.

### 6. `RoleManager.createRequestRoleIntent` resolves to no activity

- **Seen in:** Fossify Launcher, which asks for `ROLE_HOME` with `startActivityForResult`.
- **Device behaviour:** the permission controller answers. A role the app already holds returns
  `RESULT_OK` at once; anything else shows a dialog.
- **Robolectric:** the intent targets `org.robolectric.permissioncontroller`, which has no activity.
  Under `ShadowActivity` the start is simply recorded. `ShadowRoleManager` has `addHeldRole` but
  nothing that answers the request.
- **Suggested fix:** a `ShadowRoleManager` hook that answers request intents for held roles
  (`RESULT_OK`). Or at least document the expected intent, so tests can answer it.
- **Workaround here:** `DeviceHome.answer` handles `REQUEST_ROLE` and the default-apps settings
  screens.

### 7. `BatteryManager.getIntProperty(BATTERY_PROPERTY_CAPACITY)` is `Integer.MIN_VALUE`

- **Seen in:** Kvaesitso. Its clock widget shows the battery as "-2,147,483,648%".
- **Device behaviour:** every phone reports its capacity, status and so on. `Integer.MIN_VALUE`
  means "this device's battery doesn't support the property".
- **Robolectric:** `ShadowBatteryManager` returns `Integer.MIN_VALUE` for any property a test hasn't
  set. There's also no sticky `ACTION_BATTERY_CHANGED`, so `registerReceiver(null, filter)` returns
  null.
- **Suggested fix:** default `CAPACITY` to 100 and `STATUS` to a real status, and send the sticky
  `ACTION_BATTERY_CHANGED` once at startup.
- **Workaround here:** `DeviceState` sets both, and sends the broadcast, at startup.

## Not Robolectric bugs (recorded so nobody files them)

- **`W/Bundle: Key android.max_aspect expected Float but value was a java.lang.Integer`**, with a
  `ClassCastException` stack trace (TinyBit). `BaseBundle.getFloat` logs that warning on a device
  too and returns the default. It's noise, not a failure.
- **`InaccessibleObjectException` in `j$.util.DesugarCollections.<clinit>`** (TinyBit). Core library
  desugaring reflects on `java.util.Collections$SynchronizedCollection.mutex`. On JDK 17+ that needs
  `--add-opens=java.base/java.util=ALL-UNNAMED`, which is a host JVM flag rather than a shadow. It
  would be worth adding to Robolectric's documented `--add-opens` list for running desugared APKs.
  The simulator now passes it.
- **TinyBit's `StackOverflowError` binding its own services.** A bind made inside a service's
  `onCreate` re-created that service. That was the simulator's eager bind in `Navigator`, not
  Robolectric's `bindService`, which only records the bind. Fixed here: a bind made while a service
  is being created is deferred, as the system defers it.
