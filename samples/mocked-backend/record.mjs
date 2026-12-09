// Records Heron against the mocked backend as an .rcrec, through a local simulator-service: the
// service's own recorder writes each screen version and each input, as the hosted viewer's Record
// does. run.sh starts what this talks to; see README.md.
//
// node record.mjs --apk heron.apk --out heron.rcrec [--catalog <dir>]
import fs from "node:fs";
import path from "node:path";
import { parseArgs } from "node:util";
import { POLL, POLL_ID, catalogExpectations, expectations } from "./heron.mjs";

const { values: args } = parseArgs({
  options: {
    apk: { type: "string" },
    out: { type: "string", default: "heron.rcrec" },
    catalog: { type: "string" },
    service: { type: "string", default: "http://127.0.0.1:8766" },
    "admin-token": { type: "string", default: process.env.SIM_ADMIN_TOKEN },
    mockserver: { type: "string", default: "http://127.0.0.1:1080" },
    "mockserver-ca": { type: "string", default: "build/mockserver-ca.pem" },
    "poll-server": { type: "string", default: "http://127.0.0.1:8090" },
  },
});
if (!args.apk) throw new Error("--apk <heron debug APK> is required");

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const log = (...a) => console.log(new Date().toISOString().slice(11, 19), ...a);

async function call(url, init = {}) {
  const res = await fetch(url, init);
  if (!res.ok) throw new Error(`${init.method ?? "GET"} ${url}: ${res.status} ${await res.text()}`);
  return res;
}
const post = (url, body) =>
  call(url, { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(body) });

// 1. The poll: a live composition on the poll server.
const poll = await (await post(`${args["poll-server"]}/control/polls`, POLL)).json();
log("poll", poll.id, "stream", poll.stream);

// 2. MockServer: the stand-in AppView, the stream forwarded to the poll server, 404 for the rest.
const ms = (p, body) =>
  call(`${args.mockserver}/mockserver/${p}`, { method: "PUT", body: JSON.stringify(body) });
await ms("reset", {});
const program = expectations({ stream: poll.stream, pollServer: args["poll-server"] });
if (args.catalog) {
  const files = fs.readdirSync(args.catalog).map((name) => ({
    name,
    bytes: fs.readFileSync(path.join(args.catalog, name)),
  }));
  program.push(...catalogExpectations(files));
}
await ms("expectation", program);
log("mockserver", program.length, "expectations");

// 3. The app, registered on the service with all of its traffic sent to MockServer.
const admin = { "X-Simulator-Admin-Token": args["admin-token"] };
await call(`${args.service}/admin/simulator/apps/heron`, {
  method: "PUT",
  headers: { ...admin, "content-type": "application/json" },
  body: JSON.stringify({
    label: "Heron (mocked backend)",
    network: "wifi",
    maxSessionMinutes: 30,
    httpProxy: new URL(args.mockserver).host,
    proxyCaPem: fs.readFileSync(args["mockserver-ca"], "utf8"),
  }),
});
await call(`${args.service}/admin/simulator/apps/heron/apks/phone`, {
  method: "PUT",
  headers: { ...admin, "content-type": "application/vnd.android.package-archive" },
  body: fs.readFileSync(args.apk),
});
log("registered", args.apk);

// 4. A session, followed as a viewer: the service records the frames it sends one.
const start = await (
  await call(`${args.service}/api/simulator/v1/apps/heron/sessions`, {
    method: "POST",
    headers: { ...admin, "content-type": "application/json" },
    body: JSON.stringify({ mode: "phone" }),
  })
).json();
const secret = start.secret;
const ws = new WebSocket(`${args.service.replace("http", "ws")}${start.socketPath}?secret=${secret}`);
let live = false;
let rcrec = null;
const results = [];
ws.onmessage = (m) => {
  if (typeof m.data !== "string") return;
  const msg = JSON.parse(m.data);
  if (msg.type === "stage" && (msg.stage === "live" || msg.stage === "paused")) live = true;
  if (msg.type === "lane") live = true;
  if (msg.type === "record" && msg.rcrec) rcrec = msg.rcrec;
  // Results come back in the order the commands went.
  if (msg.type === "result") results.shift()?.(msg);
  if (msg.type === "ended") {
    log("session ended", JSON.stringify(msg));
    process.exit(3);
  }
};
await new Promise((r) => (ws.onopen = r));
ws.send(JSON.stringify({ type: "hello", binary: false, ack: false }));
while (!live) await sleep(500);
log("session", start.sessionId, "live");

let nextId = 1;
function cmd(body) {
  return new Promise((resolve) => {
    results.push(resolve);
    ws.send(JSON.stringify({ type: "command", id: `c${nextId++}`, ...body }));
  });
}
async function waitFor(text, seconds = 60) {
  for (let i = 0; i < seconds; i++) {
    const found = await cmd({ cmd: "find", text });
    if (JSON.stringify(found).includes(text)) return found;
    await sleep(1000);
  }
  throw new Error(`"${text}" never showed`);
}
const votes = (option, count) =>
  post(`${args["poll-server"]}/control/polls/${POLL_ID}/votes`, { option, count });

// 5. The scenario, recorded.
await waitFor("Sign in as guest to Bluesky");
ws.send(JSON.stringify({ type: "record", action: "start" }));
await sleep(1500);
await cmd({ cmd: "tap", text: "Sign in as guest to Bluesky" });
await waitFor("Settling an argument. Vote!");
await sleep(2000);
// The poll card up the screen, under the post's text.
await cmd({ cmd: "swipe", x1: 270, y1: 700, x2: 270, y2: 380, durationMs: 700 });
await sleep(3000);
// Vote for SwiftUI: a tap the card's composition handles on the server, which recomposes it.
const swift = await waitFor("SwiftUI");
log("vote", JSON.stringify(swift).slice(0, 160));
await cmd({ cmd: "tap", text: "SwiftUI" });
await sleep(3000);
// Other people vote: each a recomposition the app follows.
for (const [option, count] of [[2, 6], [0, 9], [2, 14], [1, 5]]) {
  await votes(option, count);
  await sleep(2500);
}
// The poll closes: the card recomposes to its results, a different layout, and the stream ends.
await post(`${args["poll-server"]}/control/polls/${POLL_ID}/close`, {});
log("closed", JSON.stringify(await (await call(`${args["poll-server"]}/control/polls/${POLL_ID}`)).json()));
await sleep(5000);

ws.send(JSON.stringify({ type: "record", action: "stop" }));
for (let i = 0; i < 60 && !rcrec; i++) await sleep(500);
if (!rcrec) throw new Error("the recording did not stop");
const res = await call(`${args.service}${rcrec}`, {
  headers: { "X-Simulator-Session-Secret": secret },
});
fs.writeFileSync(args.out, Buffer.from(await res.arrayBuffer()));
log("wrote", args.out);
ws.close();
process.exit(0);
