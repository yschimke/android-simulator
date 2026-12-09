# Handover: a Wasm (CMP) simulator frontend, and a browser benchmark of every frontend

The goal has two parts:

- **The new frontend.** Play a simulator device's screen in the browser with rc-players' Compose Multiplatform Wasm player, fed by the RC stream the service already serves.
- **The benchmark.** Benchmark that frontend against the others in a real browser, and answer the user's question: *"Would that be a better option now?"*

The repositories are `yschimke/android-simulator` (the simulator, with its service and web viewer) and `yschimke/rc-players` (the players, the stream protocol and the creation library).

## Where things stand

### rc-players

These are merged to `main`:

- the RC streams stack, #1110 to #1117;
- #1120, the `.rcrec` recording format with document tracks;
- #1121, which publishes `rc-player-edit-stream-grpc`;
- #1122, the post-merge review fixes.

The last three were set to squash auto-merge on green CI. Check they landed before you start.

Reading on `main`:

- `docs/design/RC_STREAM.md`: the protocol.
- `docs/design/RC_CHANGESETS.md`: the changeset encoding and its measurements.
- `docs/design/RC_STREAM_RECORDING.md`: the recording format.

Message types:

- Downstream: Start 0x01, Document 0x02, Changeset 0x03, End 0x04.
- Upstream: Hello 0x41, Display 0x42, Ack 0x43, Resync 0x44, Event 0x45.

Main APIs:

- Creator side: `RcStreamSource` and `RcStreamSender`.
- Player side: `RcStreamReceiver`.
- CMP player: `RcStreamPlayer(downstream: Flow, onUpstream, …)` in `rc-player-compose`.

**The WIP branch is `agent/rc-stream-wasm-frontend`** (commit 932c4bbf, branched from `main`). It has no PR yet.

- It adds `rc-player/wasm/.../StreamContent.kt`. With `?stream=<ws url>`, it opens a WebSocket, decodes the binary frames with `RcStreamMessage.decodeDownstream`, and feeds them to `RcStreamPlayer`. It sends the player's upstream messages back on the same socket.
- It publishes counters on `window.rcPlayerStream`: `documents`, `changesets`, `bytes`, `drawn` and `drawnAt` (from `performance.now()`, counted on each Ack), `ended` and `errors`.
- `Main.kt` routes to it when `?stream=` is set. It also makes `loadHostTypefaces` and `postPlayerEvent` `internal`.
- `rc-player/wasm/build.gradle.kts` adds the `:rc-player-edit-stream` dependency.
- **Status: it compiles (`:rc-player-wasm:compileKotlinWasmJs`) but has never run in a browser.**

### android-simulator

**Branch `agent/rc-stream-web`** (commit 16ead3b, pushed, no PR yet) adds `?render=rc` to the web viewer:

- The service serves the screen as an RC stream on `GET …/sessions/{id}/displayList.rcstream?device=…` (a WebSocket). See `ServeSimulatorRoutes.kt` near line 1607 and `SimulatorRemoteDisplays.kt`.
  - The first message is a whole document; every later one is a changeset from the version the page acked.
  - The page sends the **text** frame `frame` when the device's screen changes. The service then sends what the page lacks, skipping any screens it missed.
- `viewer.js` (from about line 632) applies the stream with rc-players' Wasm receiver (`/rc-player/edit-stream/rcEdits.mjs`, staged by the `StageRcStreamReceiver` task) and draws each version with the **TypeScript** player (`/rc-player/bundle.js`).
  - It patches the TS player's `loadBitmap` so URL images load.
  - If the stream can't open, it falls back to fetching a whole document on each frame (`displayList.rc`).
  - Counters are on `window.rcStreamStats`: `documents`, `changesets`, `bytes`, `shown`, `errors` and `fetched`.
- The content security policy allows `'wasm-unsafe-eval'`.
- The branch pins `rc-players = "4.7.1-SNAPSHOT"` (`gradle/libs.versions.toml`). `settings.gradle.kts` adds `mavenLocal()` when that version is a snapshot. **Don't merge it on a snapshot.** Move it to a released rc-players version first. The PR also needs visual evidence; see "Visual evidence" in `AGENTS.md`.
- Verified end to end in Chromium with the demo app: one document, then one changeset per tap. The fallback path and the embed page also work.

## Frontends to benchmark

| # | Frontend | How it's selected | Notes |
|---|---|---|---|
| 1 | Picture frames | the viewer's default | Frames arrive as images and are drawn with `createImageBitmap` (`viewer.js`, about line 594 and line 792). |
| 2 | RC fetch | `?render=rc` with the stream blocked | Each screen change fetches a whole `displayList.rc` and draws it with the TS player. |
| 3 | RC stream, TS player | `?render=rc` | Changesets applied by the Wasm receiver, drawn by the TS player. |
| 4 | RC stream, CMP Wasm player | **to build** | The WIP above. The page has to host the rc-players Wasm app. |
| 5 | (optional) displaylist.js | no viewer switch yet | `simulator-web/displaylist.js` draws displaylist/1 frames with Canvas 2D. `docs/design/SIMULATOR_DISPLAY_LISTS.md` documents `.github/benchmarks/display_list_benchmark.py`, which has an `--rc` mode. |

What to measure, per frontend and per scenario (static screen, a tap that changes text, scrolling a list, an animation):

- **Bytes:** wire bytes per screen change.
- **Latency:** from the tap to the new pixels on screen. Use `performance.now()` at the click, then `shown` or `drawnAt`. For picture frames, use the drawn bitmap.
- **Frames:** frames shown per second during the animation.
- **Cost:** main-thread time (a Chrome trace, or `PerformanceObserver` long tasks) and JS heap.
- **Startup:** cold start, i.e. time to the first frame, including Wasm download and compile. The CMP player's bundle is large.
- **Fidelity:** a screenshot of each frontend's frame next to the picture frame. Fonts and URL images are the usual differences.

Run each case several times and report medians. Put the results in a design doc (rc-players `RC_CHANGESETS.md` already has an "end to end" section to extend, or add one in android-simulator's `docs/design/SIMULATOR_DISPLAY_LISTS.md`). Show any table you publish to the user.

## Open design questions for #4

1. **Who sends `frame`.** In #3 the host page sends the text frame `frame` when the screen changes. In #4 the socket lives inside Wasm, so the page can't reach it. Pick one:
   - **(a)** The service pushes on its own when the device's screen changes, without waiting for `frame`. This is the cleanest option and helps every frontend. Check the route at `ServeSimulatorRoutes.kt` around line 1607.
   - **(b)** The Wasm app exports a hook, for example `window.rcPlayerStreamFrame()`, that sends `frame`.
   - **(c)** The page owns the socket and passes frames to Wasm through `postMessage`.
2. **Hosting.** Serve the rc-players Wasm app from the service: a `rc-player-wasm` dist artifact staged like `StageRcStreamReceiver`. Then either iframe it into `viewer.js` with `?stream=wss://…/displayList.rcstream?device=…` (the iframe needs the admin header or token: check how the viewer authenticates the socket), or load it in the page directly. The CSP already allows Wasm.
3. **URL images.** The CMP player loads `ENCODING_URL` bitmaps itself through `RcImageLoader`. Check that the service's image URLs (`…/displayList/{device}/{token}/{sha-256}.png`) resolve from the player's origin and pass auth.
4. **Display and Event upstream.** For taps and rotation, the service needs `Display`, and `Event` for document actions. Today the viewer sends input through its own control channel, so check that the paths don't double up.

## How to run things

### Build

The snapshot has to be in Maven Local first. In rc-players (`main`, or your branch):

```sh
./gradlew publishToMavenLocal        # 4.7.1-SNAPSHOT by default
```

In android-simulator (`agent/rc-stream-web`):

```sh
build-brief ./gradlew --max-workers=2 :simulator-cli:installDist :simulator-service:installDist
```

### Run the service

Use JDK 21. Make up your own admin token.

```sh
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 PATH=/usr/lib/jvm/java-21-openjdk-amd64/bin:$PATH
export ANDROID_HOME=/opt/android-sdk ANDROID_SDK_ROOT=/opt/android-sdk
export SIM_ADMIN_TOKEN=<random hex> SIM_SANDBOX=none SIM_ALLOW_UNSANDBOXED=1 SIM_PORT=8091 SIM_HOST=127.0.0.1 SIM_POOL=none
export SIM_STATE_DIR=<scratch dir>/state
export ANDROID_SIMULATOR_HOME=<android-simulator>/simulator/cli/build/install/android-simulator
exec <android-simulator>/simulator/service/build/install/simulator-service/bin/simulator-service
```

- Leave `SIM_GUESTS` unset; with it on, the service requires a GitHub sign-in.
- The service needs `ANDROID_HOME`.

### Drive it with Playwright

The demo is at `http://127.0.0.1:8091/simulator/demo?render=rc`. Send the header `X-Simulator-Admin-Token: <token>`, then click the visible **Start** button and wait for `window.rcStreamStats.shown + fetched >= 1`. The first boot takes up to about 3 minutes.

The previous session's e2e script did this:

- It tapped "TAP ME" three times, at `box.y + box.height * (433 - 89) / (757 - 89)` in the canvas.
- After each tap it waited for `shown + fetched` to grow.
- It asserted exactly one document, then at least three changesets, with no errors and no fetches.
- Its fallback mode blocked the receiver with `page.route('**/rc-player/edit-stream/**', r => r.abort())` and asserted that documents were fetched instead.

Rewrite it as a benchmark harness, and keep it in the repo this time, for example under `.github/benchmarks/`.

## Gotchas

- **Wasm tests can't run in a cloud session.** `kotlinWasmToolingSetup` downloads from codeload.github.com, which returns 403 there. Compiling and producing the dist (`:rc-player-edit-stream-js-dist:jsDistZip`) do work; CI runs the Wasm tests.
- **Don't commit rc-players' `kotlin-js-store/`.**
- **Format before committing:**
  - rc-players: `./gradlew ktfmtFormat`; after changing a public API, `updateKotlinAbi`.
  - android-simulator: `./gradlew ktfmtFormat`; CI runs `ktfmtCheckAll`.
- **Commit and PR conventions:**
  - Commit as the human (`Yuri Schimke`).
  - No AI `Co-authored-by` trailers, and no session links. android-simulator enforces this with a CI gate.
  - Branches are `agent/...`; titles follow Conventional Commits.
  - Fetch `origin main` before each push.
  - Merge only when the user asks.
