# The inspect plugin

What looks into a running app with nothing in its APK. The bridge passes it to apksim on each launch, for its own
`strictMode`, `leaks`, `theme`, `privacy`, `browser` and `share` commands and those of the app's life. Each command answers one line of JSON, or `error: …`.

## `strictmode [on | off | clear]` (`StrictModeWatch`)
The framework's own StrictMode on the app's main thread and process: from before the app's providers and
`Application.onCreate` with `--plugin-opt inspect.strict=true`, or from `strictmode on`. The answer has `on`, `total` and
`violations`, an entry for each kind and place in the app (`type`, `message`, `thread`, `count`, `stack`). Violations also
go to the app's log, as on a device. What apksim or Robolectric does itself is left out.

An app that sets its own policies replaces these, as on a device: `replaced` names which, and `strictmode on` takes over
again. Cleartext traffic and the count of an activity's instances are not looked for.

## `leaks` (`Leaks`)
The activities that the app destroyed and still holds, as LeakCanary finds them. A destroyed activity costs one weak
reference. `leaks` collects garbage and answers `retained` (still held 5 s after it was destroyed) and `pending` (not yet
late). `leaks clear [retained]` forgets them. Fragments, views and view models are not watched.

`leaks dump FILE.hprof [replace]` waits until none is pending, and writes a heap dump if any is retained. In it each is
the `referent` of a `watchClass` whose `retained` is true, with its `className` and `description`: what Shark needs to
name the path that holds it. **The file has all of the process's memory, a typed password included.** The names of
`Leaks.Watched` and its fields are read from the dump, so they are a format.

## `reads [on | off | clear]` (`PersonalReads`)
The calls in the app's own code, its libraries' included, that read personal data: device and SIM ids, accounts, contacts,
calendar, call log, messages, location, the clipboard and the installed apps. From before `attachBaseContext` with
`--plugin-opt inspect.reads=true`, or from `reads on`. The answer has `on` and `reads`, an entry for each API and place:
`api`, `data`, `detail` (`android_id`, or a provider's address with what was looked up left out), `count`, `firstMs`,
`lastMs`, `thread` and `stack`. The value read is never in it.

A call that was refused is listed too, as the app asked. Calls by reflection, from native code, or through Play services
are not. apksim tells the plugin of the methods under `calls` in its descriptor, and costs nothing for others.

## `inspect.android-id`, `inspect.clipboard` (`Marks`)
Options that give the device these values before the app starts, for the bridge's `privacy` command to follow. The bridge
keeps the app data of such a launch apart, since both stay in it.

## `ui theme` (`ThemeReader`)
What `MaterialTheme` gave the layouts on screen, resolved: Material 3, Material, and Wear Compose's two. Read from the
layout tree by reflection, so a minified app answers an empty list.

| Key | Meaning |
| --- | --- |
| `themes` | One entry a theme, the most used first; a nested one (a dark card, a dialog) is its own |
| `system` | `material3`, `material`, `wear-material3` or `wear-material` |
| `resolvedTokens` | `colorScheme`: role to `#AARRGGBB`; `typography`: role to its style; `shapes`: role to its description |
| `nodes`, `bounds` | The layout nodes under it, and the part of the screen they cover |
| `fonts.fonts` | Each family, weight and style the text asked for: `resolvedFamily`, the `sourceFile` of a font resource, `uses` and up to three `samples` |
| `consumers`, `consumerNodeIds` | Always empty for now |
| `truncated` | `true` when the screen had more than 20,000 nodes |

## `app-control` (`AppControl`)
What the system does to the app: `finish` (the activity in front), `state` (what its saved state holds), `components`
(what its manifest declares), `stop-service COMPONENT|ACTION`, and `screen [on | off]`, the display's power.

## `leaving` (`LeavingApp`)
What the app opens outside itself, kept instead of being lost. The start goes on as it would without the plugin.
- `leaving pages` lists the web pages it opened (`id`, `url`), and `leaving close ID` drops one.
- `leaving share` shows the last share and where it can go. `dismiss`, `copy` and `to TARGET` answer it, and
  `keep off` stops keeping them. In a word, `%20` is a space.

## What was checked
`check.sh` drives [`samples/inspected`](../../../samples/inspected) on apksim. The plugin adds no measurable time or
memory to a launch, but an apksim with a plugin starts cold: a process that apksim prepared ahead is not used.

On an apksim from before `CommandHandler.background`, `leaks` holds the app still while it works, and `ui theme` is
unknown. On one from before `ApksimPlugin.onCall`, `reads` answers an error.
