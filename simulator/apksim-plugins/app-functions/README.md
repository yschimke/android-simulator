# The App Functions plugin

`getSystemService(AppFunctionManager.class)` for an app that is its own agent: ML Kit's Agent API finds the app's functions
with it and calls them. apksim has no such service, as the framework's manager looks functions up in the device's document
index (AppSearch), which is not there either. `aglose-bridge` adds this plugin when the app's manifest has an
`AppFunctionService`. It needs nothing of our fork: `api=1`, no command.

- **Found:** `searchAppFunctions` and `getAppFunctionStates` answer from the metadata in the APK's assets, read by the
  simulator's own classes (`AppFunctions` and `AppFunctionMetadata` of `simulator/core`, in the jar).
- **Called:** `executeAppFunction` binds the app's `AppFunctionService` and calls it as the system would, with
  `BIND_APP_FUNCTION_SERVICE` for that call. An answer, an error and a cancellation come back.
- **On and off:** `setAppFunctionEnabled` is kept while the app runs, and `isAppFunctionEnabled` answers by it. A function
  that is off can still be called, and `getAppFunctionStates` tells what the APK says.

**Not there:** the functions of other apps (calling one is `ERROR_DENIED` without `EXECUTE_APP_FUNCTIONS`, and else
`ERROR_FUNCTION_NOT_FOUND`), functions registered while the app runs (`registerAppFunction`), and our `appfunctions` command.

**How it is put in place.** `AppFunctionsPlugin` replaces the `app_function` entry in the framework's table of system
services, by reflection, and puts the first one back when the plugin is closed.

## What was checked
`check.sh` drives [`samples/appfunctions`](../../../samples/appfunctions), which finds, calls and cancels functions of its
own. By hand: a real app's assistant on ML Kit's Agent API.
