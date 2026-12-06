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
bitmaps the app no longer holds, which a frontend forgets after that frame. A raster (a draw the
format can't describe) is an image too, keyed by its pixels, so an unchanged one is sent once.
This is the frontend-neutral half of the split. The app keeps running on the JVM, and what crosses to
a frontend is data that any language can draw.

## How a frame is recorded

`DisplayLists.recordDisplay(id, reset)` composes a display's windows as `Displays.capture` does
(wallpaper, dim, each window's surface, then its view tree), with `Displays.drawInto`. It draws
onto `DisplayListCanvas`, a `Canvas` that records each call instead of rasterising it. The views'
own `draw` runs unchanged, so a custom view's `onDraw` records too.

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
`scaleX`, `skewX`, `underline`, `strike` and `fakeBold`. A path's conics (circles and arcs) become
cubics. A frontend skips an op it doesn't know.

Anything else is pixels: a paint with a shader (gradients), a color filter, a mask filter, a path
effect, a non-`srcOver` blend mode, a perspective matrix, a `Picture`, glyph runs, nine-patches,
vertices, or mesh drawing. Each falls back to a `raster` op. A frame counts its `draws` and how many
of them were `rasters`.

## Fidelity

- In `DisplayListsTest`, a view tree replayed in Java from the JSON matches the tree drawn directly,
  apart from anti-aliasing. That tree has text, shapes, a clipped path, an image, alpha, rotation and
  a gradient.
- In Chromium, `displaylist.js` draws the same frame with 0.37% of pixels differing by more than a
  little. Nearly all of those are text, drawn with the browser's fonts.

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
| sysui/app | 540×960 | 30 | 24 | 32.2 | 7.8 | 0% | 39% | 61% | 23 (3) | 4.6 | 15 |
| sysui/shade | 540×960 | 33 | 31 | 64.5 | 24.1 | 12% | 21% | 67% | 75 (9) | 15.8 | 27 |
| sysui/home | 540×960 | 41 | 52 | 66.2 | 80.3 | 0% | 96% | 4% | 12 (4) | 2.0 | 14 |
| sysui/drawer | 540×960 | 39 | 76 | 16.8 | 84.8 | 0% | 95% | 5% | 17 (6) | 3.1 | 21 |
| wearsysui/launch | 454×454 | 29 | 7 | 23.1 | 1.1 | 0% | 0% | 100% | 7 (0) | 1.1 | 6 |
| adaptive/launch | 540×960 | 43 | 25 | 60.8 | 11.1 | 0% | 0% | 100% | 55 (0) | 11.1 | 26 |

| Scene | Prepare ms | Draw 1× ms | Draw 2× ms | PNG decode ms | PNG draw 1× ms | PNG draw 2× ms |
|---|---:|---:|---:|---:|---:|---:|
| sysui/app | 1.4 | 7.2 | 27.5 | 4.2 | 0.3 | 18.3 |
| sysui/shade | 2.2 | 11.7 | 29.4 | 4.6 | 0.4 | 24.9 |
| sysui/home | 9.4 | 4.7 | 23.6 | 5.8 | 0.3 | 26.1 |
| sysui/drawer | 12.2 | 4.5 | 23.9 | 3.6 | 0.3 | 17.4 |
| wearsysui/launch | 0.0 | 1.1 | 2.7 | 1.7 | 0.1 | 10.8 |
| adaptive/launch | 0.0 | 6.3 | 18.8 | 4.4 | 0.3 | 17.3 |

What it says:
- **Recording costs what a screenshot costs**, 7–76 ms here. (`displayList` is a read, as
  `screenshot` is: it does not wait the 250 ms settle of a command that changes the screen.)
- **A frame of views and text is 2–20× smaller than its PNG**: 1.1 KiB against 23 KiB for the
  watch, 11 KiB against 61 KiB for the adaptive app.
- **Rasters decide the first frame.** The launcher's wallpaper is one full-screen raster (69 KiB of
  base64), so the home screen and drawer start larger than their PNGs. A raster is an image by its
  pixels, so the next frames of a quiet screen send its id alone: the home screen's steady frame is
  2.0 KiB against 80 KiB, the drawer's 3.1 KiB against 85 KiB. Before rasters had ids, every frame
  carried them, and a steady frame was as large as the first. Next: draw gradients as operations,
  so the first frame is small too.
- **The browser draws a display list at 2× in about the time it scales the PNG to 2×** (19–30 ms in
  software Chromium), with text and edges drawn at that scale rather than magnified. At 1× the PNG is
  a blit (under 1 ms) and the display list is 1–12 ms.

## Limits and next steps

- **Text** uses the frontend's fonts. Next, send the typeface (or glyph runs with positions) for
  exact text.
- **`saveLayer`** records only alpha. A layer whose paint has a color filter or blend mode is one
  raster at its restore: its content drawn again through its paint. A blend mode then composites
  `srcOver`, as below.
- **Blend modes.** A draw with a blend mode other than `srcOver` becomes a raster of that draw
  alone, composited `srcOver`. So a mode that depends on the destination (`clear`, `srcIn`,
  `dstOut`, …) loses its effect on what was drawn before it. Next: carry the blend mode in the op
  where Canvas 2D has an equivalent (`globalCompositeOperation`), or rasterize the draw together with
  its destination.
- **Compose** draws onto the same software canvas, so its shapes and text record as ops. How
  much of a real Compose screen falls back to rasters (gradients, shadows, `graphicsLayer` effects)
  hasn't been measured yet.
- **Paths** are read with `PathIterator`, which needs API 34 or later. On earlier levels a drawn path
  is a raster, and so is every draw under a path clip, clipped by the path itself, until the clip is
  restored away. A `clear` or `src` fill under such a clip is an `erase` raster of the clip, then
  the color as a raster.
- **Perspective.** A draw or clip under a perspective matrix is pixels: a clip is kept in device
  space, and the draws under it are rastered through it until it is restored away.
- **Frontend.** The next step is a `displayList` stream on the service's websocket, so the web device
  view redraws frames at its own scale, with screenshots as the fallback.
