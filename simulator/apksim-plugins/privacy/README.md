# The privacy plugin

What an app reads of its user, for the bridge's `privacy` command. Only a launch with `--privacy-canaries` has it.

It is apart from the [inspect plugin](../inspect/README.md) because it has to hear of the framework's calls (`calls` in its
descriptor), which aglose's plugin API has nothing for. So it runs on our fork of apksim only.

## `reads [on | off | clear]` (`PersonalReads`)
The calls in the app's own code, its libraries' included, that read personal data: device and SIM ids, accounts, contacts,
calendar, call log, messages, location, the clipboard and the installed apps. It is on from before
`attachBaseContext`. The answer has `on` and `reads`, an entry for each API and place:
`api`, `data`, `detail` (`android_id`, or a provider's address with what was looked up left out), `count`, `firstMs`,
`lastMs`, `thread` and `stack`. The value read is never in it.

A call that was refused is listed too, as the app asked. Calls by reflection, from native code, or through Play services
are not. apksim tells the plugin of the methods under `calls` in its descriptor, and costs nothing for others.

## `privacy.android-id`, `privacy.clipboard` (`Marks`)
Options that give the device these values before the app starts, for the bridge's `privacy` command to follow. The bridge
keeps the app data of such a launch apart, since both stay in it.

## What was checked
The inspect plugin's `check.sh` runs it on [`samples/inspected`](../../../samples/inspected).
