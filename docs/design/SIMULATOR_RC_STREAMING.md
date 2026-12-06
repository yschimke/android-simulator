# Remote Compose streaming: a document, then patches

**Status:** design, not implemented. It builds on the experimental Remote Compose (RC) rendering in
[SIMULATOR_DISPLAY_LISTS.md](SIMULATOR_DISPLAY_LISTS.md#experimental-remote-compose).

## Why

With `?render=rc`, each frame that says the screen changed makes the page fetch a whole document
(`GET …/displayList.rc`), and the TypeScript player loads it from scratch
(`RcdPlayer.loadFromArrayBuffer`). A document is 0.5–8 KiB. A steady frame is the same size as the
first one, because images are URLs and every draw is written again.

displaylist/1 behaves the same way. Its steady frames are 1.1–16 KiB of JSON, because every op is
sent again and only images are sent once by id. Neither format sends less when one view changes:
a blinking cursor, a clock tick, a toggle, or a scroll step costs a whole frame of ops.

A simulator screen changes a little from one frame to the next. This design sends a first document,
then patches that change the structures the player already holds. A quiet frame then costs nothing,
and a small change costs about the size of what changed.

## Goals and non-goals

Goals:
- A quiet frame sends nothing. A frame where one view changed sends about that view's ops.
- Any RC player can still draw the result. What a player holds after a patch is a plain RC
  document: the one the service would have written for that frame.
- It works with rc-players 4.5.2 and androidx alpha24 as they are, at some cost, and gets cheaper
  as players gain the upstream changes listed below.
- Resynchronising is simple, using the `stream`/`seq` idea from displaylist/1.

Non-goals:
- Recording less. The device still records the whole display each frame (5–36 ms). Patches save
  bytes on the wire, transcoding, and player work. They don't save recording.
- RC layout components, animation or touch inside the player. The documents stay plain canvas
  drawing, and the simulator drives every frame.
- Changing displaylist/1 for its current readers. New ops are added so that frontends skip them, as
  the format already allows.
- Saved captures (`displayList.rc?whole=true`). A capture stays one self-contained document.

## What Remote Compose already has

I checked these against the jars in `~/.gradle/caches/modules-2/files-2.1/androidx.compose.remote/`
(remote-core, remote-creation-core, remote-player-core and remote-player-view, all 1.0.0-alpha24)
with `javap -c -p -constants`. I checked the TypeScript player in rc-players 4.5.2's
`bundle.js` (staged at `simulator/service/build/resources/main/rc-player/`) by reading its source.

| Capability | What it does | Where |
|---|---|---|
| **Update document** | `CoreDocument.applyUpdate(CoreDocument)` builds an id map of the live document's `TextData`, `BitmapData`, `FloatConstant`, `IntegerConstant`, `LongConstant` and `DataListFloat`. For each op of those six types in the update with a matching id, it calls `update(other)` and `markDirty()`. No other op is touched. | Java: `CoreDocument.applyUpdate` and its two lambdas. TS: `applyUpdate(delta)` in `CoreDocument`, same six types. |
| Update header | Header property `DOC_DATA_UPDATE` (12) marks a document as an update (`CoreDocument.setUpdateDoc`/`isUpdateDoc`). | `Header` constants; `CoreDocument.mIsUpdateDoc`. |
| Android entry | `RemoteComposePlayer.updateDocument(byte[])` parses the bytes and calls `RemoteComposeView.applyUpdate`, which calls `CoreDocument.applyUpdate`, then invalidates. | remote-player-view bytecode. |
| TS entry | **None.** Nothing in `bundle.js` calls `applyUpdate`. `RcdPlayer` has `loadFromArrayBuffer`, `getDocument`, `getRemoteContext`, `repaint`, `setTheme`, but no update method. `RemoteComposeBuffer` (the parser) is not exported. | `bundle.js`: the `RcdPlayer` class and the `RC` export list. |
| Named values | `NamedVariable` types are color, float, string, image, int, long, float array and path. The writer has `addNamedColor/String/Int/Float/Long/Bitmap/BitmapUrl`. `RemoteContext` has `setNamed{Color,String,Boolean,Integer,Float,Data}Override`. | `NamedVariable`, `RemoteComposeWriter`, `RemoteContext`. |
| Setting named values | Android: `setUserLocal{String,Int,Color,Float,Bitmap}`. TS: `createHostApi(player).set('USER:<name>', v)` for float, int, color, string and float array. It refuses long, and has no image or path. The page's control panels already use it (`pushValues` in `viewer.js`). | `RemoteComposePlayer`; `createHostApi` in `bundle.js`. |
| Draws read variables | A draw's float argument that is a NaN carries a variable id. `DrawBase4.updateVariables` → `Utils.idFromNan` (`& 0x3FFFFF`, 22 bits) → `RemoteContext.getFloat`. A paint can take its color by id (`PaintBundle.setColorId`). The writer's `drawTextRun(String, …)` stores the string with `addText` and draws it by id, so **every text run is already a `TextData` that `applyUpdate` can change.** | `DrawBase4`, `DrawText`, `Utils`, `PaintBundle`, `RemoteComposeWriter.drawTextRun`. |
| Conditional ops | `ConditionalOperations` (op 178) is a container whose list runs when a comparison of two floats (EQ, NEQ, LT, … ) holds. A variable can turn a subtree on or off. | `ConditionalOperations`; writer `conditionalOperations`. |
| Referenced ops | `ReferencedOperations` (op 142) is a body by id, and `IncludeReferencedOperations` (op 245) includes it. Inclusion happens **once, at load**: `initFromBuffer` → `expandMacros` → `LoomManager.expandAll`. The body is re-inflated through a forked `RemapContext` (a macro's ids are renamed). It is a load-time macro, not a live reference: changing a body later doesn't change what is drawn. | `CoreDocument.initFromBuffer`, `IncludeReferencedOperations.materialize`. |
| Ids | Ids start at `RemoteComposeState.START_ID` = 42. `cacheData(Object)` takes `createNextAvailableId()`, so ids follow the order things are written, and one op inserted early shifts every id after it. `RemoteComposeBuffer` also has explicit-id forms (`addText(int, String)`, `addFloat(int, float)`, `addColor(int, int)`, …). `RemoteComposeState.setNextId(int)` is public, and the writer's `mState` is protected. | `RemoteComposeState`, `RemoteComposeBuffer`, `RemoteComposeWriter`. |
| Compression | Header `COMPRESS` (31) with `COMPRESSION_DEFLATE`. The TS player inflates such a document in `RemoteComposeBuffer.fromArrayBuffer`. Its `inflateZlib` rejects a preset dictionary (`flg & 32`). | `Header`; `isCompressed`, `decompressDocument`, `inflateZlib` in `bundle.js`. |
| TS load | Each `loadFromArrayBuffer` makes a new `CoreDocument`, destroys the paint context (and its bitmap cache) and the remote context, then runs `applyDataOperations`. The page's `rcTeach` keeps URL images in its own map across loads. Its `loadBitmap` skips an id it has already seen, so a `BitmapData` whose URL changes under the same id would not be fetched again. | `RcdPlayer.loadFromArrayBuffer`; `viewer.js`. |

In short, RC can **update values in a live document**: text, floats, ints, longs, float lists and
bitmaps by id, and named values by name. It **cannot change structure** in place: it can't add or
remove a draw, a path or a clip. Paths (`PathData`) and colors (`ColorConstant`) are not among the
six types `applyUpdate` touches.

## Where stable identity comes from

The transcoder only sees what the recorder sends: a flat displaylist/1 op list. Today that list has
no marker of which window or view drew what.

- **Windows.** `Displays.drawInto` draws the wallpaper, a dim, each window's surfaces, then each
  window (`Root`: its view, `LayoutParams`, index and location) inside a `save`/`saveLayer`, and
  calls `root.view.draw(canvas)`. Each of these steps is an obvious group, and the recorder knows
  which `Root` it is drawing.
- **Views.** `root.view.draw(canvas)` is a software draw: `DisplayListCanvas` is a plain `Canvas`
  over an `ALPHA_8` bitmap. `ViewGroup.drawChild` therefore draws each child straight onto it, with
  no `RenderNode` in between. The recorder sees canvas calls, not views. No Robolectric shadow of
  `View` or `ViewGroup` exists in the repo today (a search for `@Implements(View.class)` and
  `ViewGroup.class` found none). Per-view identity has to be added. The candidate is a shadow of
  `ViewGroup.drawChild` that, when the canvas is a `DisplayListCanvas`, brackets the child's draw
  with a group marker.
- **Compose.** An `AndroidComposeView` is one view. Its layout nodes draw onto the same canvas. Below
  that view, identity would need a Compose hook. Until then, a Compose window is one group.

A group's **key** has to be stable across frames, and it doesn't have to mean anything:

| Level | Key |
|---|---|
| Wallpaper, dim | `wallpaper`, `dim:<window index>` |
| Window | `w:<n>`, from a counter in a `WeakHashMap<View, Integer>` of window root views, so a window keeps its key while its root view lives |
| View | `v:<n>`, from the same kind of counter over views. `View.getId()` is added for debugging, not identity, because ids repeat |

A key says where a group is. Whether it changed is decided by content: the hash of the group's ops,
taken **relative to the matrix at the group's start**. A child under a `ScrollView` then hashes the
same after a scroll, and only the parent's translation changes. A `RecyclerView` that rebinds a
view under the same key just looks like a changed group.

## Options

### A. Pure RC: values in a live document

The service writes a document whose structure stays fixed. Each value that can change is a
variable, and each frame is an update document (`DOC_DATA_UPDATE`) or a set of named values.

- **Ids:** the writer picks them. Ids stay stable as long as the structure is the same.
- **Works for:** text that changes (every run is already a `TextData`), a progress value, a clock,
  a color, a translation that is a float variable (a scroll), and a subtree switched by
  `ConditionalOperations`.
- **Fails for:** anything that adds or removes a draw, a clip or a path: a new list row, a dialog,
  a ripple. Making every literal a variable roughly doubles a document (a `FloatConstant` is 9 bytes
  where an inline float is 4), and a value only helps if a frame changes it and nothing else.
- **Players:** Android supports it today (`updateDocument`). TS has the core code but no entry
  point.

A is a good tool for one case, a frame where a group's structure is the same and only its text
changed. It is not a streaming protocol on its own.

### B. An envelope: groups by key, patched

The document is a tree of **groups**. A group's body is RC bytes with slots where its children go.
The first message carries every group. Later messages replace a group's own bytes, re-list its
children (which covers inserting and removing), or forget a group. The player's document is the
groups put together in order: header, then the root group with each slot filled in, recursively.

For any group's bytes to be spliced in anywhere, each group must stand alone:

| State | How a group stands alone |
|---|---|
| Matrix | The group is wrapped in `save`/`restore`. Its matrix changes are written relative to the matrix at its start, as the transcoder already does per save level. |
| Paint | `Pen` writes only what changes from the last draw. At a group's start it forgets, so the group's first draw writes a whole paint. |
| `saveLayer` alpha | The transcoder multiplies a layer's alpha into its draws' colors. A child's bytes then depend on its parents' alpha: a fade re-sends the faded subtree. This is acceptable to start with. Later, write the alpha as a variable (option A). |
| Ids | Each group's ids (paths, texts, bitmaps) come from ids that no other live group holds. The service allocates them from a free list, through the writer's `mState.setNextId` or the buffer's explicit-id calls, and frees them when the group goes. Ids must fit in 22 bits (`Utils.idFromNan`). |
| Rasters | A raster is device pixels drawn under the inverse matrix. Its bytes change when its group moves. |

- **Ids:** keys come from the recorder (above). RC ids are allocated per group and never shift.
- **Players:** this needs no player change to start. The page splices bytes and calls
  `loadFromArrayBuffer`, which takes 0.2–3 ms per the existing table, and Android calls
  `setDocument`. An upstream splice can replace the reload later.
- **Costs:** a `save`/`restore` and a whole paint per group. This costs nothing on a quiet frame,
  but makes the first frame larger. Groups smaller than a threshold are folded into their parent.

### C. Diff successive documents by operation

The service encodes each frame as a whole document, as it does today, and diffs its operations
against the last one it sent (Myers over the encoded ops). A patch is a list of op-range edits.

- **Ids:** ids follow write order, so any insertion renumbers every later text, path and bitmap,
  and every draw that refers to them. The diff blows up unless ids are first made stable, which
  needs the per-group allocation from B.
- **Gains over B:** none that matter. It finds changes without the recorder's help. B's content
  hashes already do that per group.
- **Costs:** a diff per frame, and patches that mean nothing (an op range has no owner) and are
  hard to check.

### D. Compress against the last document

The fourth option, found while checking the code. It uses no structure at all.

- **D1: WebSocket `permessage-deflate` with context takeover.** The deflate window (32 KiB) holds
  the documents just sent (0.5–8 KiB each). A document that repeats most of the previous one then
  compresses to its differences, plus deflate's overhead. The browser inflates it natively. Ktor 3.6
  ships `WebSocketDeflateExtension` (in `ktor-websockets`), and the service doesn't install it today
  (`SimulatorServiceMain` installs `WebSockets` with only `maxFrameSize`). Server and page need no
  protocol work. The only work is to send documents over the socket instead of fetching them.
- **D2: deflate with the previous document as a preset dictionary.** This is explicit and works over
  HTTP, but rc-players' `inflateZlib` rejects a dictionary, so it needs an upstream change. It also
  has no advantage over D1 on a socket.

D saves bytes on the wire only. The service still transcodes a whole document, and the player
still parses and loads one. It is still the cheapest first step, and it sets the baseline that B
must beat.

### Recommendation

Do them in layers:

1. **D1 first:** send each display's whole document over the session socket, with
   `permessage-deflate`. This is the baseline. It may already make a quiet or nearly quiet frame a
   few dozen bytes.
2. **B for structure.** Window groups first, then view groups once the `drawChild` hook exists.
   Players splice and reload, which needs no upstream change.
3. **A for values, inside B.** When a group's ops are the same apart from text strings, send an
   update document of its `TextData` instead of its bytes. It applies without a reload on Android
   now, and on the web once rc-players has an entry point.
4. **Upstream splice:** a player API that replaces a group's ops in a live document without
   reloading it.

C is not worth building. Its ids problem is solved by B, and once they are solved, B's keys give
more than a diff does.

## Wire format

### Framing

Use the session's existing socket (`…/sessions/{id}/ws`) and its binary frame: a `u16` meta length,
JSON meta, then a payload. The meta's `type` is `rc`:

```json
{"type":"rc","device":"phone","kind":"base","stream":7,"seq":1,"width":540,"height":960,
 "size":5132,"crc32":2873561322}
```

`size` and `crc32` describe the **assembled** document. The page checks them after each message.
A mismatch means its model drifted, and it asks for a reset.

The payload is a list of records: `u8` kind, `u16` key length, the key in UTF-8, `u32` body length,
and the body.

| Kind | Key | Body |
|---|---|---|
| `header` | none | The document's header op bytes (size, density behaviour). Only in a `base`. |
| `root` | the root group's key | none |
| `put` | a group's key | `u16` child count, then for each child a `u32` byte offset into the bytes and the child's key; then the group's own RC bytes. Defines or replaces the group: its bytes and its child list. Children not in a `put` keep their bytes. |
| `drop` | a group's key | none. The group and its ids are forgotten. A parent's new child list says it is no longer drawn. `drop` frees it. |
| `values` | a group's key, or none | An RC update document (`DOC_DATA_UPDATE`) applied with `applyUpdate`. No reload. The page sends a reset if it cannot apply one. |

A `base` (`seq` 1) holds `header`, `root` and a `put` for every group. A `patch` holds `put`, `drop`
and `values` records. Inserting a view is a `put` of the new child, and a `put` of its parent with
the new child list. The parent's own bytes are usually small, because its children's bytes are
not in them.

Client to server:

| Message | Meaning |
|---|---|
| `{"type":"rcStream","device","on":true}` | Start or stop RC messages for a device's screen (in place of `displayList.rc` fetches). |
| `{"type":"frameAck","seq"}` | The existing acknowledgement, reused for back-pressure. |
| `{"type":"rcReset","device"}` | Send a base: the page saw a gap, a key it doesn't know, a failed check, or a load error. |

`GET …/displayList.rc` stays as it is: the whole document, for a page without the socket, and the
`whole=true` capture.

### Sequencing, resync and reset

There are two streams, one on top of the other:

- **Device to service:** displaylist/1's `stream`/`seq`, unchanged. `SimulatorRemoteDisplay`
  already asks for `reset` on a gap or an unknown image. Such a reset only changes the service's
  input. Unchanged groups hash the same, so the page sees an ordinary patch.
- **Service to page:** one `stream` per base, per connection and device. Each base starts a new
  `stream` at `seq` 1, and each patch is `seq + 1`. The page applies a message only if it continues
  its stream. Otherwise it drops it and sends `rcReset`.

The socket is ordered and reliable, so the service's model of the page is simply what it sent. It
diffs the next frame against that model without waiting for acknowledgements. Gaps only come from
a reconnect, a bug, or a page that reloaded. A new connection always starts with a base.

### Back-pressure and coalescing

Reuse the frame loop's rule: at most `maxInFlight` unacknowledged messages per connection, then
wait up to `FRAME_ACK_TIMEOUT_MILLIS`. While stalled, the service records nothing. When the page
catches up, the service records the newest frame and diffs it against what it sent, so every frame
in between is skipped at no extra cost. A patch larger than about a base sends a base instead.

### Images and other resources

- **Bitmaps stay URLs by content** (`…/displayList/{device}/{token}/{sha-256}.png`) inside group
  bodies. Nothing about them is streamed. A group that draws an image carries its own `BitmapData`
  URL op (about 100 bytes) under its own id. The service now knows which live groups name which
  URLs, so it can keep exactly those images servable instead of `DisplayListImages`' 64 orphans.
- A **changed bitmap** is a new URL. If the group is otherwise unchanged, that is a `values`
  record carrying a `BitmapData` update. The page's URL loader must then load a new URL under a
  known id. Today it skips any id it has seen.
- **Paths** are in their group's bytes. A static icon's path is sent once, because its group
  doesn't change.
- **Shared resources** can live in a `defs` group drawn first, whose ids other groups use. That
  will matter once text carries typefaces.
- **Embedded images** (`DisplayListImages.embedded`) are for captures only and are not streamed.

## What the players need

| Need | TypeScript (rc-players) | Android / JVM (androidx) |
|---|---|---|
| Load a whole document | `loadFromArrayBuffer` (exists) | `setDocument(byte[])` (exists) |
| Value update | Add `RcdPlayer.applyUpdate(bytes)`: parse, `CoreDocument.applyUpdate`, repaint. The core code exists, only the entry is missing. | `updateDocument(byte[])` (exists) |
| Splice and reload (B) | Page code only: keep the group tree, put it together, load it. | Host code only: the same, then `setDocument`. |
| Keep resources across loads | `loadFromArrayBuffer` destroys the paint context and its bitmap cache. Add a reload that keeps bitmaps and fonts, or URL bitmaps natively (already an open item). | Not measured. |
| Splice in place | New: an API that replaces a marked range of ops (a group) in the live `CoreDocument`, then runs `registerVariables` and the data pass over the new ops. `ReferencedOperations` doesn't do this, because it is expanded at load. | Same, upstream in androidx `CoreDocument`. |
| Load-time behaviour to confirm | Whether anything assumes ids rise through a document (`CoreDocument.mCurrentId`, `getNextId`). Whether the header carries an op count or body length that splicing would break. The transcoder writes no components, so the body is a flat op list. | Same core. |

rc-players is this project's own player, so its changes can land with the prototype. The androidx
changes are feature requests. The Compose Multiplatform player (rc-players' CMP) was not checked.

## The recorder and transcoder

- **displaylist/1** gains `["group", key]` … `["end"]` ops. They are bracketed inside
  `Displays.drawInto` around the wallpaper, the dim, and each window, and later inside the
  `drawChild` shadow around each view. `displaylist.js` and `DisplayLists.replay` skip ops they
  don't know.
- **`DisplayListRc`** writes per group. It hashes each group's ops relative to its starting matrix
  and keeps the RC bytes of the last hash it saw for each key, so an unchanged group isn't
  transcoded again. At each boundary it resets `Pen` and wraps the group in `save`/`restore`, with
  ids from that group's allocation. Writing a whole document stays the same code path: put every
  group together.
- **`SimulatorRemoteDisplay`** keeps, per connection, the keys, hashes and ids it sent, and returns a
  base or a patch instead of a document.

## Costs and risks

- **No saving on recording.** Each frame still records the whole display. Transcoding drops to the
  changed groups.
- **A larger first frame:** a `save`, a `restore` and a whole paint per group. View groups below a
  size threshold fold into their parent. Measure this overhead before choosing the threshold.
- **Drift.** The page's assembled document must equal the service's. The `size`/`crc32` check
  catches drift at run time. A test checks that putting a base's groups together gives exactly the
  bytes of the whole document for the same frame, and that the same holds after a patch.
- **State across boundaries.** Matrix, paint, a collapsed (singular) matrix and `saveLayer` alpha
  are all carried in the transcoder today. Each needs a defined state at a group's start.
- **Rasters and faded subtrees** re-send more than what visibly changed (see the table under B).
- **Reload cost.** A splice-and-reload repeats the player's load work (0.2–3 ms) and its
  `fontsReady` wait on every change. That is acceptable at simulator frame rates. In-place splicing
  is the fix.
- **A hook into `ViewGroup.drawChild`.** It is not verified that Robolectric's own shadows leave
  room for it. If they don't, window groups still work and view groups wait.

## First slice

1. **Measure offline first.** Add a mode to the transcoder's `Main` (it already turns frames into
   `<n>.rc`) that reports, for a sequence of frames, each document's size; its size deflated alone;
   its size deflated with context takeover (one `Deflater` flushed with `SYNC_FLUSH` between
   documents, which is what `permessage-deflate` sends); and, with window groups, the patch's size.
   This answers whether D1 alone is enough before any protocol exists.
2. **Window groups.** Bracket `Displays.drawInto`'s steps with `group`/`end`. Make the transcoder
   write per group. Stream `base`/`patch` over the socket. The `?render=rc` page puts groups
   together and reloads. Check `size`/`crc32`.
3. **Text values.** When a window group differs only in its strings, send `values`, but only if
   every changed draw's other arguments are unchanged too. A left-aligned run's draw carries the
   string's length as its end and context end (`DisplayListRc.text`), and its RTL flag is inferred
   from the string; `applyUpdate` changes neither. So a string of the same length and direction
   is a `values` update, and anything else replaces the group. Add `RcdPlayer.applyUpdate` to
   rc-players.

To measure it, extend `.github/benchmarks/display_list_benchmark.py --rc`. Its steady frames today
are frames where nothing changed. Add scenes where a little changes: the shade's clock across a
minute (with `--faketime`), one character typed in a text field, one scroll step in the drawer,
and a toggle. For each step, report:

| Column | Meaning |
|---|---|
| displaylist/1 KiB | The steady frame as today: every op again |
| RC KiB | The whole document as today |
| RC deflated (context) bytes | D1: the document deflated with the earlier ones in the window |
| RC patch bytes | B: the `patch` message |
| Apply ms | In Chromium: splice and `loadFromArrayBuffer`, against loading the whole document, and `applyUpdate` for a `values` patch |
| Pixels differing | The assembled document drawn against the whole document, which must be 0% |

The slice is worth keeping if a one-view change costs far less than a steady displaylist/1 frame,
both as a patch and deflated in context, and the assembled document draws the same pixels as the
whole one.
