# Display lists: frames as drawing, not pixels

**Status:** first slice. `displayList` records a display's frame as `displaylist/1` operations.
`DisplayLists.replay` is the reference renderer, in Java, and `simulator-web/displaylist.js`
redraws a frame with Canvas 2D. The web pages don't use it yet.

## Why

Today a frontend gets a frame as a PNG at the device's pixel size, so it scales a picture. A display
list is what the app drew: rectangles, paths, text and images, under a matrix and clips. A frontend
draws it again at its own scale (a browser at its `devicePixelRatio`, a zoomed inspector, a vector
export). A frame that changes little is also small: images go once and are then referred to by id. A
bitmap whose pixels change is sent again under its id, and a frame's `dropped` lists the ids of
bitmaps the app no longer holds, which a frontend forgets after that frame. A display's frames are
numbered (`stream`, and `seq` from 1 within it), so a frontend that sees a gap knows another reader
took a frame, with any images it sent, and asks again with `reset`. A raster (a draw the
format can't describe) is an image too, keyed by its pixels, so an unchanged one is sent once.
This is the frontend-neutral half of the split. The app keeps running on the JVM, and what crosses to
a frontend is data that any language can draw.

## How a frame is recorded

`DisplayLists.recordDisplay(id, reset)` composes a display's windows as `Displays.capture` does
(wallpaper, dim, each window's surface, then its view tree), with `Displays.drawInto`. It draws
onto `DisplayListCanvas`, a `Canvas` that records each call instead of rasterising it. The views'
own `draw` runs unchanged, so a custom view's `onDraw` records too.

Two things the hardware renderer draws are not canvas calls, so the recorder adds them:

- **Elevation shadows.** A parent draws its child's shadow around the child's render node, and
  Compose draws a layer onto a software canvas without its node. For a Compose layer with
  elevation (where the APK kept Compose's names), the recorder renders that layer's shadow alone
  through a `HardwareRenderer`, lit as the window is, and records it as a raster under the layer.
  The layer's content stays as ops. The outline comes from `RenderNode.setOutline`, which the
  converter routes through `SoftwareRenderNodes`, because the platform has no getter for it.
- **What shows through a window.** A window is a layer of its own on the device, so a clear in it
  shows what is beneath it, such as a `SurfaceView`'s surface (Flutter draws into one). A
  Remote Compose document has no layers, so a clear there would erase the surface too. Where a
  window clears itself, the recorder draws its surfaces beneath again, inside what it cleared.

A canvas's overloads call one another, for example `saveLayerAlpha` calls `saveLayer`, and
`clipRect(RectF)` calls `clipRect(float…)`. The recorder records only the outermost call, so nothing
is recorded twice.

## displaylist/1

```json
{"format":"displaylist/1","width":1080,"height":2400,"draws":42,"rasters":1,
 "images":{"1":{"png":"<base64>","width":16,"height":16}},
 "ops":[["matrix",1,0,0,1,0,0],["rect",10,10,90,70,{"c":-15374912,"s":"stroke","w":6}], …]}
```

| Op | Arguments |
|---|---|
| `save`, `restore` | |
| `saveLayer` | bounds or null, alpha 0–255 |
| `matrix` | `a b c d e f`, absolute (device = matrix × local), sent only when it changes |
| `clipRect` | `l t r b`, `intersect` or `difference` |
| `clipPath` | path, `intersect` or `difference` |
| `color` | ARGB int, blend mode |
| `paint` | paint (the whole clip) |
| `rect`, `oval` | `l t r b`, paint |
| `rrect` | `l t r b rx ry`, paint |
| `arc` | `l t r b start sweep useCenter`, paint |
| `line` | `x0 y0 x1 y1`, paint |
| `path` | `{"d": SVG path data, "fill": "winding" or "evenOdd", "inverse"?}`, paint |
| `text` | string, `x y` (baseline), text paint, and for a run `ltr` or `rtl`: a run is laid out in that direction in the order given; text without one is laid out bidirectionally, as `drawText` does |
| `image` | image id, source rect or null, destination rect, paint or null |
| `raster` | `x y w h`, image id, optional `erase`: a draw the format can't describe, as device pixels under the current clip, drawn at their own size; an `erase` raster is a mask whose alpha clears what is beneath it |

A paint is `{"c": ARGB, "s": "stroke"|"fillStroke" (fill when absent), "w", "cap", "join",
"miter", "aa", "filter"}`. A text paint also carries `size`, `family`, `weight`, `italic`, `align`, `letterSpacing`,
`scaleX`, `skewX`, `underline`, `strike` and `fakeBold`; letter-spaced text in the system face of its
`family` also has `advances`, each UTF-16 char's advance with the spacing (0 for the rest of its
cluster), for a frontend without letter spacing to place clusters by. An app's own font has none: a
frontend draws it in the system face, whose glyphs would not fit its advances. A path's conics (circles and arcs) become
cubics. A frontend skips an op it doesn't know.

A shape's paint may carry a gradient, which the frontend draws with Canvas 2D's gradients; the
paint's color then counts for its alpha alone, as on Android:

```json
{"c": -16777216, "shader": {"t": "linear", "p": [0, 0, 540, 960], "colors": [-15062420, -10508128], "stops": [0, 1]}}
```

| `t` | `p` |
|---|---|
| `linear` | `x0 y0 x1 y1` |
| `radial` | `x0 y0 r0 x1 y1 r1`: from the start circle to the end one (Android's two-point conical gradient; a plain radial one starts from its center, radius 0) |
| `sweep` | `cx cy start`: `start` in radians, clockwise from +x |

Points are in the draw's own space: the shader's local matrix is applied to them, which works when it
keeps circles round (rotation, uniform scale, translation). `stops` (0 to 1, never decreasing) are
absent when the colors are evenly spaced. Android blends a gradient's colors premultiplied, and
Chromium's canvas unpremultiplied; `displaylist.js` cuts each span between stops of different alpha
into steps blended as Android blends them, so a fade to transparent matches.

Anything else is pixels: a shader other than such a gradient (a bitmap, a composed shader, a
repeating, mirrored or decal gradient, one under a skewing local matrix), a gradient on text or a
hairline (drawn in another space than the gradient's), a color filter, a mask filter, a path
effect, a non-`srcOver` blend mode, a perspective matrix, a `Picture`, glyph runs, nine-patches,
vertices, or mesh drawing. Each falls back to a `raster` op. A frame counts its `draws` and how many
of them were `rasters`.

## Fidelity

- In `DisplayListsTest`, a view tree replayed in Java from the JSON matches the tree drawn directly,
  apart from anti-aliasing. That tree has text, shapes, a clipped path, an image, alpha, rotation and
  a gradient.
- In Chromium, `displaylist.js` draws the same frame with 0.37% of pixels differing by more than a
  little. Nearly all of those are text, drawn with the browser's fonts.
- In Chromium, each kind of gradient (linear with stops, radial, two-point conical, sweep, a
  rotated and scaled one, a fade to transparent alone and under a half-alpha paint) matches
  Android's own drawing within 3 levels per channel. The one exception is a single pixel on a
  rotated sweep's seam.

## Cost

`.github/benchmarks/display_list_benchmark.py` launches sample apps headless and, for each scene,
times `screenshot` against `displayList` (with `reset`, a whole frame) over the control channel. It
measures the frame's size, and how much of it is images, rasters and operations. It also records
the steady-state frame (`displayList` again, nothing changed). In Chromium, through
`display_list_draw.js`, it times `prepare` and `draw` at 1× and 2× against decoding the screenshot
and drawing it scaled:

```sh
./gradlew :simulator-cli:installDist :samples:sysui:assembleDebug \
  :samples:wearsysui:assembleDebug :samples:adaptive:assembleDebug
python3 .github/benchmarks/display_list_benchmark.py --java <JDK 21> \
  --cli simulator/cli/build/install/android-simulator/bin/android-simulator \
  --app sysui=samples/sysui/build/outputs/apk/debug/sysui-debug.apk \
  --app wearsysui=samples/wearsysui/build/outputs/apk/debug/wearsysui-debug.apk \
  --app adaptive=samples/adaptive/build/outputs/apk/debug/adaptive-debug.apk
```

Medians of 5 runs (10 in the browser) on a 4-core 2.1 GHz Xeon container. "Steady" is a frame of
the same screen once the frontend has the frame before it:

| Scene | Size | Screenshot ms | Frame ms | PNG KiB | Frame KiB | Images | Rasters | Ops | Draws (rasters) | Steady KiB | Steady ms |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| sysui/app | 540×960 | 43 | 31 | 32.0 | 7.8 | 0% | 39% | 61% | 23 (3) | 4.6 | 19 |
| sysui/shade | 540×960 | 38 | 36 | 64.1 | 24.1 | 12% | 21% | 67% | 75 (9) | 15.8 | 28 |
| sysui/home | 540×960 | 48 | 11 | 66.2 | 10.0 | 0% | 76% | 24% | 12 (3) | 2.1 | 12 |
| sysui/drawer | 540×960 | 29 | 12 | 16.7 | 14.6 | 0% | 75% | 25% | 17 (5) | 3.3 | 11 |
| wearsysui/launch | 454×454 | 20 | 5 | 23.1 | 1.1 | 0% | 0% | 100% | 7 (0) | 1.1 | 5 |
| adaptive/launch | 540×960 | 32 | 20 | 60.8 | 11.1 | 0% | 0% | 100% | 55 (0) | 11.1 | 22 |

| Scene | Prepare ms | Draw 1× ms | Draw 2× ms | PNG decode ms | PNG draw 1× ms | PNG draw 2× ms |
|---|---:|---:|---:|---:|---:|---:|
| sysui/app | 1.2 | 6.7 | 22.1 | 3.2 | 0.3 | 18.7 |
| sysui/shade | 1.7 | 8.0 | 26.4 | 3.6 | 0.3 | 17.4 |
| sysui/home | 1.1 | 5.6 | 20.7 | 5.0 | 0.3 | 18.0 |
| sysui/drawer | 1.4 | 5.9 | 21.8 | 4.0 | 0.3 | 18.7 |
| wearsysui/launch | 0.0 | 0.9 | 2.7 | 1.7 | 0.1 | 6.9 |
| adaptive/launch | 0.0 | 5.9 | 17.0 | 3.6 | 0.3 | 16.8 |

What it says:
- **Recording costs what a screenshot costs, or less**, 5–36 ms here. (`displayList` is a read, as
  `screenshot` is: it does not wait the 250 ms settle of a command that changes the screen.)
- **A frame of views and text is 2–20× smaller than its PNG**: 1.1 KiB against 23 KiB for the
  watch, 11 KiB against 61 KiB for the adaptive app.
- **Rasters decide the first frame, and gradients are no longer rasters.** The launcher's wallpaper,
  a full-screen gradient, was one 69 KiB raster; as a gradient op it is a few dozen bytes. The home
  screen's first frame is 10 KiB against 80 KiB before (66 KiB as a PNG), and the drawer's 15 KiB
  against 85 KiB. What is still pixels there is three small rasters around the app icons. A raster
  is an image by its pixels, so the next frames of a quiet screen send its id alone: about 2–3 KiB
  for the home screen and drawer.
- **The browser draws a display list at 2× in about the time it scales the PNG to 2×** (19–30 ms in
  software Chromium), with text and edges drawn at that scale rather than magnified. At 1× the PNG is
  a blit (under 1 ms) and the display list is 1–12 ms.

## Limits and next steps

- **Text** in a system face (`sans-serif`, `serif`, `monospace`, told apart by its widths) uses the
  frontend's fonts. Text in an app's own font (Jetsnack's Karla and Montserrat) names that font's
  file by digest (`font`), and the frame sends the file once per stream (`fonts`); the RC writer
  embeds it in the document, so the player draws it as text in the app's face. A Google Font the
  app got from the host's cache (Play services' fonts provider, or `google_fonts` in Flutter) is
  named instead (`google`): the document names `google:<Family>`, and the CMP player
  (`?googleFonts=/fonts/google/`) fetches the family the first time it meets it, from
  `/fonts/google/<family>/fonts.json` and its faces, which the service serves from that cache. The
  browser keeps the files a week; the player keeps each family for the page's life. A face whose bytes
  can't be read (before API 31, or a collection) is its pixels. Emoji have no font in the CMP
  player, in any face.
- **`saveLayer`** records only alpha. A layer whose paint has a color filter or blend mode is one
  raster at its restore: its content drawn again through its paint. A blend mode then composites
  `srcOver`, as below.
- **Blend modes.** A draw with a blend mode other than `srcOver` becomes a raster of that draw
  alone, composited `srcOver`. So a mode that depends on the destination (`clear`, `srcIn`,
  `dstOut`, …) loses its effect on what was drawn before it. Next: carry the blend mode in the op
  where Canvas 2D has an equivalent (`globalCompositeOperation`), or rasterize the draw together with
  its destination.
- **Compose** draws onto the same software canvas, so its shapes and text record as ops. How
  much of a real Compose screen falls back to rasters (shadows, `graphicsLayer` effects, brushes
  that are not gradients)
  hasn't been measured yet.
- **Paths** are read with `PathIterator`, which needs API 34 or later. On earlier levels a drawn path
  is a raster, and so is every draw under a path clip, clipped by the path itself, until the clip is
  restored away. A `clear` or `src` fill under such a clip is an `erase` raster of the clip, then
  the color as a raster.
- **Perspective.** A draw or clip under a perspective matrix is pixels: a clip is kept in device
  space, and the draws under it are rastered through it until it is restored away.
- **Frontend.** The next step is a `displayList` stream on the service's websocket, so the web device
  view redraws frames at its own scale, with screenshots as the fallback.

## Experimental: Remote Compose

A frame can also be a [Remote Compose](https://developer.android.com/jetpack/androidx/releases/compose-remote)
document, so any Remote Compose player can draw what the app drew: the web page's TypeScript
player (rc-players), the Compose Multiplatform one, or Android's own.
`:simulator-displaylist-rc` writes each displaylist/1 frame as a document with androidx's creation
API (`remote-creation-core`, at the version the wear simulator plays). Each operation becomes the
Remote Compose operation that draws the same:

- **Shapes, paths, clips, text and bitmaps** map one to one (`DrawRect`, `DrawRoundRect`,
  `DrawOval`, `DrawArc`/`DrawSector`, `DrawLine`, `PathData` with `DrawPath`, `ClipRect`,
  `ClipPath`, `DrawTextRun`/`DrawTextAnchored`, `DrawBitmap`/`DrawBitmapScaled`). A paint is a
  `PaintBundle`, and only what changes from one draw to the next is written.
- **The matrix.** displaylist/1 sets it absolutely and Remote Compose only concatenates, so the
  writer tracks each save level's matrix and writes the difference as a translation, rotation,
  scale and skew. A `raster` and a `color` (device pixels) are drawn under the matrix's inverse.
- **A difference clip** is a clip to an enormous rectangle with the path inside it, under the
  nonzero rule (the player's only one). Each contour winds against the rectangle, or with it when
  it lies inside an odd number of others (a hole), so an island in a hole stays clipped out.
  Overlapping contours are not complemented exactly: that needs the region's geometry.
- **Gradients** are blended premultiplied in steps, as `displaylist.js` does. A sweep's start angle
  turns its stops, since Remote Compose's sweep starts at 0. A radial gradient from a circle inside
  its end circle, both on one center, starts its stops at the inner circle.
- **Images are URLs**, never bytes: `BitmapData` in its URL encoding, addressed by the image's
  SHA-256 (`DisplayListImages`). A document names the images earlier frames sent rather than
  carrying them, the same pixels always have the same address, and a player's HTTP cache keeps
  them. There is no `dropped` to follow: a player keeps what its cache keeps.

The service serves it for the web page's experimental `?render=rc`
(`SimulatorRemoteDisplay`). `GET …/sessions/{id}/displayList.rc?device=` is the device's screen as
a document, and its images are at `…/sessions/{id}/displayList/{device}/{token}/{sha-256}.png`
(immutable, by a token that grants only them). The service keeps each image the device sends once,
and asks for the whole frame again (`reset`) when the frames' numbers (`stream`, `seq`) show a frame
another reader took, or a frame names an image it never had.

`displayList.rc?whole=true` is a capture to keep rather than the next frame: `displayList` with
`whole` records a frame of its own, every image in it, without touching the display's images or
their stream, and the document carries each image as PNG bytes (`DisplayListImages.embedded`), so
any Remote Compose player draws it alone. The viewer's capture menu saves one per screen (**Save as
Remote Compose**). With `?render=rc`, the page draws each device's own screen with the TypeScript
player whenever a frame says the screen changed, instead of showing the frame's picture. The frames
still flow, as the signal.

rc-players 4.5.2 reads every bitmap as inline bytes, URL ones included. The page teaches its paint
context URLs and keeps each image it has seen across documents, as the player should.

#### The screen as an RC stream

With `?render=rc` the page plays each device's own screen as an
[RC stream](https://github.com/yschimke/rc-players/blob/main/docs/design/RC_STREAM.md): the first
document whole, each one after it as a changeset from the document the page holds. It replaces this
repository's earlier `SIMULATOR_RC_STREAMING.md`.

- **The service** keeps one `RcStreamSource` per device screen (`SimulatorRemoteDisplay`), each
  document it writes a version of it. `…/sessions/{id}/displayList.rcstream?device=&secret=` is a
  WebSocket with a sender of that stream for one page: binary frames are the stream's messages both
  ways. The service watches the device's frames itself (the same cached screenshot the session
  socket uses) and, on each one whose pixels changed, writes the screen and sends what that page
  lacks, so a player that holds only this socket needs nothing more. A page's text `frame` asks for
  the same at once. Nothing is polled while no viewer shows the session. A socket on its own
  counts as a viewer shown while it is open; the viewer page marks its own with `viewer=1`, since
  its control socket already says whether the page is shown. A session that ends closes its streams. A page that has not acked what it holds is sent nothing more until it does,
  and then the newest screen: a page that draws slowly skips the screens it missed rather than
  queueing them.
- **The page** applies each message with rc-players' stream receiver, a Wasm module
  (`rc-player-edit-stream-js-dist`, served at `/rc-player/edit-stream/`), which keeps the version
  it holds as a slot table and gives the next document's bytes to the TypeScript player. It sends
  the receiver's `Hello`, a `Resync` when a changeset does not fit, and an `Ack` once a version is
  drawn. The embed page's script policy allows Wasm (`'wasm-unsafe-eval'`) for it. Where the
  stream cannot open (no Wasm, no socket), each frame fetches a whole `displayList.rc` instead.
  `window.rcStreamStats` counts the documents, changesets and bytes that came.

On a phone app whose screen changes by a line of text (the Data Layer sample's counter), the first
document is 1,417 bytes and each tap's changeset 34 to 44 bytes, where each tap fetched four whole
documents before (one per frame signal; the stream sends nothing for a frame that drew the same
screen).

### Cost and fidelity

`display_list_benchmark.py --rc` writes each scene's frame and steady-state frame as documents and,
through `display_list_rc_draw.js`, times the TypeScript player loading and drawing the frame's
document in Chromium. It also counts the pixels that differ by more than 16 levels from
`displaylist.js` drawing the same frame, and from the screenshot. The same frames as the tables
above, at 1× (density 1):

| Scene | RC KiB | RC steady KiB | RC images KiB | Load cold ms | Load ms | Draw ms | RC vs displaylist.js | RC vs screenshot | displaylist.js vs screenshot |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| sysui/app | 2.4 | 2.4 | 2.3 | 37.9 | 2.1 | 1.2 | 0.00% | 2.44% | 2.44% |
| sysui/shade | 8.0 | 8.0 | 5.9 | 19.9 | 1.9 | 1.5 | 0.00% | 3.39% | 3.39% |
| sysui/home | 1.4 | 1.4 | 5.7 | 8.2 | 0.7 | 3.0 | 0.01% | 0.15% | 0.16% |
| sysui/drawer | 2.1 | 2.1 | 8.2 | 6.4 | 0.5 | 2.9 | 0.03% | 0.42% | 0.44% |
| wearsysui/launch | 0.5 | 0.5 | 0.0 | 1.9 | 0.2 | 0.1 | 0.00% | 25.39% | 25.39% |
| adaptive/launch | 5.0 | 5.0 | 0.0 | 7.0 | 1.2 | 1.4 | 4.83% | 5.43% | 4.90% |

What it says:
- **The same pixels as `displaylist.js`** on five of six scenes (under 0.05% differ). The sixth,
  the adaptive app, differs by Compose's letter spacing: Remote Compose's canvas text has no letter
  spacing (its `PaintBundle` carries typeface, weight and italic, but not spacing, as of
  1.0.0-alpha25; only a laid-out text component's `TextStyle` has it, and rc-players 4.5.2 ignores
  it there too). The watch's 25% is its round mask, which the screenshot has and both drawings lack.
- **Documents are a third to a half the size of displaylist/1's JSON**: binary, and with images as
  URLs. Because images are URLs, a steady frame is the same size as the first. The images are fetched
  once, as PNGs, and then come from the cache.
- **Loading is the cost**: the first load fetches and decodes the images (2–38 ms), and later loads
  take 0.2–3 ms. A draw is 0.1–3 ms, under `displaylist.js`'s 1–8 ms, since the player keeps no
  layer canvases.

Open items:
- **Scale.** The documents are in the display's pixels, and the player scales a document by its
  density. At density 2 it stretches one unevenly, so the page draws at 1×, as the screenshots are.
  Next: write the header's density behavior so a player scales the document to a HiDPI canvas.
- **Player gaps (rc-players 4.5.2)**: URL bitmaps (taught by the page for now), a path's fill
  rule, two-point conical gradients, letter spacing (the converter places a spaced left-to-right
  text's clusters at its `advances`; right-to-left spaced text is still drawn tight), and a
  fill-and-stroke drawn twice. Text
  decorations (underline, strike-through, fake bold) are not written yet.
- **A `saveLayer`** is a save whose alpha multiplies its draws until the restore. That differs from
  a layer where the draws overlap.

### Viewer frontends in a browser

Which frontend should show a device's screen? [`viewer_frontends.js`](../../.github/benchmarks/viewer_frontends.js)
plays the same session four ways in Chromium (Playwright, 1280×900, DPR 1, cache cleared per run)
and reads bytes and main-thread time from the DevTools protocol:

- **picture**: the default; the session socket's frames, drawn to a canvas.
- **rc-fetch**: `?render=rc` with the stream receiver blocked, so each frame fetches a whole
  `displayList.rc` for the TypeScript player.
- **rc-stream**: `?render=rc`; the RC stream above, played by the TypeScript player.
- **cmp**: `?render=cmp`; rc-players' Compose Multiplatform player (Wasm, Skiko), served by the
  service at `/rc-player/cmp/` and framed over the screen with `?stream=` pointing at the same
  `displayList.rcstream`. Input stays on the viewer (the frame takes no pointer events).
  A `?render=cmp` page fetches the player's scripts, Wasm and fonts (`fonts/fonts.json`) at low
  priority as soon as it loads, so they download while the app launches and the frame takes
  them from the browser's cache. Jetchat on a local service, a cold cache throttled to 40 Mbit/s,
  three runs: Start → first drawn screen 13.2–13.5 s before, 11.1–11.8 s after; frame made →
  first drawn 7.0 s → 4.4–4.6 s, the rest being the player's own Wasm start and first document.
  Compiling the Wasm on the page as well saved nothing measurable, so it only fetches.

Two apps, five runs each, medians: the Data Layer sample's phone app (`demo`, a counter and a
button) and the desktop sample (`desktop`, a status label, a 100-row list and an always-spinning
square). A local service on one 4-core container, so absolute times are pessimistic; compare rows.
"KB received" is everything the page received over its sockets. An RC page asks its session socket
for frames without pictures (`pictures: false`): each frame still says the screen changed, as a
header alone, and the screen's own data comes as the RC stream or fetched documents, the "of it the
screen" column. Image fetches (once per image, then cached) are in neither.

**Startup** (Start → first drawn screen; assets are the page's own scripts, Wasm and fonts):

| app | frontend | first screen ms | assets KB | first screen KB |
|---|---|---:|---:|---:|
| demo | picture | 341 | 253 | 28.6 |
| demo | rc-fetch | 798 | 1,414 | 4.4 |
| demo | rc-stream | 670 | 1,655 | 4.3 |
| demo | cmp | 1,376 | 23,138 | 19.4 |
| desktop | picture | 356 | 355 | 47.6 |
| desktop | rc-fetch | 635 | 1,516 | 4.8 |
| desktop | rc-stream | 874 | 1,758 | 20.6 |
| desktop | cmp | 1,594 | 23,240 | 21.1 |

**A tap** on the demo's button (5 taps × 5 runs; first pixels = the first screen change drawn after
the pointer went down, settled = the last):

| frontend | tap → first pixels ms | tap → settled ms | frames | KB received | of it the screen KB | main thread ms |
|---|---:|---:|---:|---:|---:|---:|
| picture | 256 | 1,264 | 3 | 63.9 | – | 64.6 |
| rc-fetch | 745 | 1,281 | 3 | 4.9 | 4.5 | 84.5 |
| rc-stream | 490 | 490 | 1 | 0.4 | 0.04 | 53.0 |
| cmp | 757 | 758 | 1 | 0.4 | 0.04 | 76.7 |

**Animation and scrolling** (desktop; 5 s with the spinner turning, then a 20-step drag of the
list, which each run starts from the top):

| scene | frontend | frames/s | KB/s received | of it the screen KB/s | main thread ms/s |
|---|---|---:|---:|---:|---:|
| animation | picture | 31.6 | 1,286 | – | 72.8 |
| animation | rc-fetch | 33.8 | 90.9 | 88.4 | 176.9 |
| animation | rc-stream | 37.6 | 4.4 | 2.4 | 148.8 |
| animation | cmp | 11.8 | 2.6 | 0.8 | 230.9 |
| scroll | picture | 3.2 | 131.6 | – | 36.0 |
| scroll | rc-fetch | 3.2 | 8.6 | 8.3 | 46.5 |
| scroll | rc-stream | 3.2 | 0.3 | 0.2 | 44.4 |
| scroll | cmp | 1.4 | 0.2 | 0.1 | 46.9 |

While the list scrolls the device itself draws about 3 frames a second, so every frontend but the
CMP player shows all of them. (An earlier run let the list reach its end after a few drags, so most
of its "scroll" was the spinner alone.)

The CMP player's low animation rate above came from its stream, not its drawing: the TypeScript
player's page nudges its stream with each frame, and the CMP player, in its own frame, cannot, so
its stream published only when its own poll found a change. The session now wakes every stream of
a device as it caches a new frame of it. Two runs on one container afterwards: animation 22.7
frames/s on the CMP player (6.9 before, same container) against 34.3 on the TypeScript one. A
larger in-flight window (4 unacknowledged versions rather than 2) changed nothing: the player acks
each version about 20 ms after it arrives.

A quiet screen costs nothing in any mode (0 frames, 0 bytes, ~3 ms/s of main thread).

**Memory and fidelity** (JS heap after the run; pixels differing by more than 24 levels from the
same run's device screenshot, the screen cropped inside its border):

| app | frontend | JS heap MB | differs from the device |
|---|---|---:|---:|
| demo | picture | 3.9 | 0.1% |
| demo | rc-fetch | 6.3 | 6.0% |
| demo | rc-stream | 6.1 | 6.2% |
| demo | cmp | 33.0 | 10.2% |
| desktop | picture | 2.7 | 0.7% |
| desktop | rc-fetch | 7.5 | 3.2% |
| desktop | rc-stream | 8.7 | 3.2% |
| desktop | cmp | 24.2 | 7.3% |

In the timed runs the demo's device screenshot, taken after the taps, still showed the button's
ripple, part faded, which no RC drawing carried: most of the RC modes' 6% there. The RC drawings
were right. A ripple's fade is a render-thread animation (`RenderNodeAnimator`), and Robolectric's
renderer drew only when the main thread asked, so the fade stopped where it was. The simulator now
draws frames while one runs (`SimulatorShadowRenderNodeAnimator`), and the ripple ends as on a
device.

![the demo button after a tap, before and after the fix](evidence/ripple-frames.png)

The screens below come from a separate `--evidence 1` run, after the CMP fixes described here.
It takes each frontend's screen at `deviceScaleFactor: 2`, the scale this repository takes visual
evidence at. The timings above are measured at 1, because a HiDPI page draws four times the pixels,
and that cost falls on the frontends that draw in the page and not on the pictures. At 2, the
pixels that differ from the device's screenshot are:

| app | picture | rc-fetch | rc-stream | cmp |
|---|---:|---:|---:|---:|
| demo | 1.0% | 1.4% | 1.4% | 4.9% |
| desktop | 4.1% | 4.8% | 4.9% | 6.8% |

![demo: device screenshot, pictures, rc-stream, cmp](evidence/viewer-frontends/demo.png)

![desktop: device screenshot, pictures, rc-stream, cmp](evidence/viewer-frontends/desktop.png)

(Each column is its own capture, so the spinner's angle differs.) The RC drawings draw the title
a weight lighter than the device. The CMP player letterboxes the screen in white where the frame's
aspect differs from the display's, part of its extra difference.

In the timed runs (the table above) the CMP player also dropped the demo button's background. That
background is a URL image written as a path on the service (`/simulator/api/…/displayList/…png`).
The player's Coil loader read a URL without a scheme as a file path, so it never requested it.
rc-players#1126 resolves such URLs against the stream's address, and the CMP page's CSP allows
`worker-src blob:` for the worker that decodes them. With both, the button draws as on the device,
as above.

What it says:
- **The CMP Wasm player is not the better screen frontend today.** It loses on every measure but
  bytes: a 23 MB first download (8.6 MB `skiko.wasm`, 4.4 MB `rcPlayer.wasm`, fonts) and 1.4–2 s to
  a first screen; 760 ms from tap to pixels where the TypeScript player takes 490; 12 frames/s on
  the spinner and 1.4 on a scroll where the others hold 32–38 and 3.2, because a Skiko frame costs
  more of the main thread it shares with the page; 24–33 MB of heap against 3–9; and the lowest
  fidelity. Its stream bytes are the TypeScript player's (both acknowledge after drawing, so a
  slower player skips more screens and receives less).
- **The RC stream with the TypeScript player is the best RC option**, and the case for RC at all.
  With the pictures gone from its socket, a page receives 4.4 KB/s while the spinner turns against
  1.3 MB/s of pictures (about 290× less; whole documents take 91), 0.4 KB for a tap against 64, and
  a first screen of 4–21 KB against 29–48. A tap settles in 490 ms against the pictures' 1.26 s. It
  draws as many frames as the pictures at about twice their main-thread cost, and a ~1.4 MB first
  download (the stream receiver's Wasm and the player).
- **Pictures stay the default.** They show something first (256 ms after a tap, 341–356 ms at
  start), draw the device's own pixels (0.1–0.7% off), and cost the least CPU and memory. Their
  price is bandwidth while the screen moves.
- **RC pages receive no pictures.** Their session socket sends each frame's header alone (the
  change signal, `codec: "none"`); the CMP page asks for pictures again only while it records a
  video, which copies them from beneath its frame.
- **The RC drawing skips in-between states.** A tap is one changeset to the final screen where the
  pictures show the ripple on the way; this is the ack-gated stream working as designed, and is why
  "settled" equals "first pixels" for RC.
