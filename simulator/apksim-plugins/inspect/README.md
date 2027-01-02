# The inspect plugin

What looks into a running app with nothing in its APK. The bridge passes it to apksim on each launch, for its own
`strictMode`, `leaks`, `theme`, `browser` and `share` commands and those of the app's life. All are `plugin inspect COMMAND`, and answer one line of JSON, or `error: …`.

It runs on aglose's plugin API (`api=1`), so it needs nothing of the fork. That API calls a command on the app's main
thread. `leaks` takes longer than that may wait, so until it is done it answers `{"later":ID}`, and `later ID` asks again.
Setting the display's power is the one thing that goes round Android's API, to Robolectric's `ShadowPowerManager`.

## `strictmode [on | off | clear]` (`StrictModeWatch`)
The framework's own StrictMode on the app's main thread and process: from before the app's providers and
`Application.onCreate` with `--jvm -Dcomposeai.simulator.strictMode=true`, or from `strictmode on`. The answer has `on`, `total` and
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

## `theme` (`ThemeReader`)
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
`check.sh` drives [`samples/inspected`](../../../samples/inspected) on apksim, with the [privacy plugin](../privacy/README.md)
too. It passes on aglose's own build without that one (`PRIVACY=`). The plugin adds no measurable time or memory to a
launch, but an apksim with a plugin starts cold: a process that apksim prepared ahead is not used.
