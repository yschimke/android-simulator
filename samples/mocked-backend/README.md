# Recording an app against a mocked backend

This sample records an app as an `.rcrec` (rc-players'
[stream recording](https://github.com/yschimke/rc-players/blob/main/docs/design/RC_STREAM_RECORDING.md)).
The app talks to a backend made up for the recording, so the recording shows exactly what you
scripted, every time.

The worked example is [Heron](https://github.com/yschimke/heron), a Bluesky client, with a post that
carries a **live poll card**. Its backend has three parts:

| Part | What it is | How it is programmed |
| --- | --- | --- |
| **MockServer** | Every HTTP and HTTPS request the app makes goes to it: the simulator's `--http-proxy` (here an app's `httpProxy` on the service), with its CA trusted (`proxyCaPem`). It plays a stand-in Bluesky AppView (the feed, the card's record) and answers 404 to everything else. | Its own REST API: `PUT /mockserver/expectation` ([`heron.mjs`](heron.mjs)) |
| **The poll server** ([`poll-server/`](poll-server)) | The live card. Each poll is a real Compose composition, rc-players' `rcDocumentHost`. MockServer forwards the card's stream host (`polls.example.com`) to it. | `POST /control/polls`, `…/votes`, `…/close` |
| **simulator-service**, run locally | Runs the app and records the session through its own recorder: a version each time the screen changes, an input record for each command. | Its admin and session API ([`record.mjs`](record.mjs)) |

## The live poll is a composition, not bound values

The card is [`PollCard`](poll-server/src/main/kotlin/ee/schimke/composeai/samples/pollserver/PollCard.kt).
It is a composable that reads the poll's Compose state:

- **Voting.** A tap on an option is a host action (`vote:<n>`). The player sends it up the stream.
  The composition handles it, and the vote recomposes the card: a tick on the option, new shares and
  new bars.
- **Other people's votes** (`POST /control/polls/{id}/votes`) are state writes, so they recompose
  the card the same way.
- **Closing** (`POST /control/polls/{id}/close`) recomposes the card to **another layout**: final
  results, with the winner in a banner of its own and the rest ranked. The options are no longer
  tappable. That final version goes out as a changeset, and then the stream ends with `End(done)`.

Each version reaches the app as an RC stream changeset, over the stream's HTTP long-poll binding
(`GET /rc/{poll}/next?stream=&held=`, `POST /rc/{poll}/up`). The app plays the stream with
rc-players' `RcStreamPlayer`. `PollServerTest` follows a poll exactly as the app does.

| Open, after a vote for SwiftUI | Closed: the final-results layout |
| --- | --- |
| ![The open poll in Heron's timeline](images/poll-open.png) | ![The closed poll in Heron's timeline](images/poll-closed.png) |

Both frames come from the sample's own recording, Heron in the simulator. In the recording's
desktop replay, long lines (the author's name, the question) clip at the edge. That comes from the
replay's font metrics, not from the card.

## Running it

You need Java 21, Node 22 and the debug APK of a Heron build that plays live cards (the fork's
`agent/rc-live-cards` branch: `./gradlew :androidApp:assembleDebug`, then
`apps/androidApp/build/outputs/apk/debug/androidApp-x86_64-debug.apk`).

```sh
samples/mocked-backend/run.sh path/to/androidApp-x86_64-debug.apk build/heron.rcrec
```

`run.sh` does the following:

1. Downloads MockServer and extracts its CA.
2. Builds the simulator, the service and the poll server.
3. Starts all three: the service in its development mode, one process and no jail (`SIM_SANDBOX=none`).
4. Runs `record.mjs`, which:
   1. starts the poll;
   2. programs MockServer;
   3. registers the APK with `httpProxy` and `proxyCaPem`;
   4. opens a session and starts recording;
   5. signs in as a guest, votes, adds other people's votes and closes the poll;
   6. downloads the `.rcrec`.

Pass a built card catalog as a third argument to play Heron's other cards from it:
`livery build rc-cards/catalog <dir> --dev-key --github yschimke/heron --tag rc-cards` in Heron. MockServer
then serves that catalog as the GitHub release Heron fetches. Without it, those cards draw as
Heron's own. The live poll needs no catalog.

Look at the recording with rc-players' desktop tools:

```sh
./gradlew :rc-player-desktop:run --args="--rcrec sheet build/heron.rcrec build/heron-sheet.png"
./gradlew :rc-player-desktop:run --args="--rcrec video build/heron.rcrec build/heron.mp4"
```

## Using it for your own app

Keep `run.sh` and `record.mjs`, and change three things:

1. **The made-up backend:** `heron.mjs`'s expectations. MockServer matches on path, query, headers
   and body, and can forward a host to a server of your own, as it does for the poll's stream.
2. **The steps:** step 5 of `record.mjs`. These are the simulator's own commands (`tap`, `swipe`,
   `find`, `type`).
3. **The live content**, if your app has any: a composable of your own in place of `PollCard`.

Without the service, `android-simulator app.apk --http-proxy 127.0.0.1:1080 --proxy-ca
mockserver-ca.pem` runs an app against the same MockServer
([docs/SIMULATOR.md](../../docs/SIMULATOR.md#your-own-proxy-mockserver)). The service is what
records `.rcrec`.
