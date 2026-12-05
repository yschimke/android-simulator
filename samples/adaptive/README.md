# Adaptive test app

A responsive, fold-aware Compose app for the simulator's display commands (`device`, `resize`,
`rotate`, `posture`; [Display, fold and device state](../../docs/SIMULATOR.md#display-fold-and-device-state)):

| Destination | Adapts with |
| --- | --- |
| all | `NavigationSuiteScaffold`: a bottom bar on a compact window or in tabletop, a rail otherwise |
| Inbox | `NavigableListDetailPaneScaffold`: one pane (list, or the opened message) below 840dp, list and detail side by side above, avoiding a separating fold |
| Photos | `LazyVerticalGrid(GridCells.Adaptive(120.dp))`: as many columns as fit |
| Player | tabletop (a horizontal half-opened fold): the picture above the fold, the controls below it; otherwise stacked |

The activity declares no `configChanges`, so every change re-creates it, and the open destination
and message must come back from saved state. The strip along the top shows what the app decided,
and each decision is logged under the `AdaptiveSample` tag:

```
I/AdaptiveSample: STATE 841x673dp class=EXPANDED nav=NavigationBar dest=PLAYER player=tabletop fold=HALF_OPENED,HORIZONTAL,NONE,separating=true tabletop=true
```

Build it and the CLI, then drive it over the control channel:

```sh
./gradlew :samples:adaptive:assembleDebug :simulator-cli:installDist
simulator/cli/build/install/android-simulator/bin/android-simulator \
  samples/adaptive/build/outputs/apk/debug/adaptive-debug.apk --control stdio --headless
```

```
{"cmd":"device","value":"phone"}
{"cmd":"tap","textContains":"Message 3:"}
{"cmd":"device","value":"foldable"}
{"cmd":"posture","value":"book"}
{"cmd":"tap","text":"Player"}
{"cmd":"rotate","value":"landscape"}
{"cmd":"posture","value":"tabletop"}
{"cmd":"screenshot","path":"/tmp/tabletop.png"}
{"cmd":"device","value":"foldable-folded"}
{"cmd":"fold","value":"open","durationMs":1500}
{"cmd":"fold","value":"close"}
{"cmd":"device","value":"tablet"}
{"cmd":"resize","widthDp":700,"heightDp":800}
```

What each step should log:

| Step | `STATE` |
| --- | --- |
| `device phone`, tap a message | `411x891dp class=COMPACT nav=NavigationBar dest=INBOX panes=1(detail) selected=2` |
| `device foldable` | `673x841dp class=MEDIUM nav=NavigationRail … panes=1(detail) selected=2 fold=FLAT,VERTICAL,NONE,separating=false` |
| `posture book` | `… fold=HALF_OPENED,VERTICAL,NONE,separating=true tabletop=false`, the message kept to the left of the fold |
| `rotate landscape`, `posture tabletop` on Player | `841x673dp class=EXPANDED nav=NavigationBar dest=PLAYER player=tabletop … tabletop=true` |
| `device foldable-folded` | `411x891dp class=COMPACT nav=NavigationBar … fold=none` |
| `device tablet` on Inbox | `1280x800dp class=LARGE nav=NavigationRail dest=INBOX panes=2(list+detail)` |
| `resize 700x800` on Photos | `700x800dp class=MEDIUM nav=NavigationRail dest=PHOTOS cols=5` |
