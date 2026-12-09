#!/usr/bin/env node
// The web viewer's ways of showing a device's screen, measured in Chromium against a running
// simulator service (docs/design/SIMULATOR_DISPLAY_LISTS.md, "Viewer frontends"):
//
//   picture    the default: each frame a picture (JPEG/PNG) on the session socket, drawn with
//              createImageBitmap;
//   rc-fetch   `?render=rc` with the stream receiver blocked: each frame fetches a whole
//              `displayList.rc` and the TypeScript player draws it;
//   rc-stream  `?render=rc`: the RC stream's changesets, applied by rc-players' Wasm receiver and
//              drawn by the TypeScript player;
//   cmp        `?render=cmp`: the RC stream played by rc-players' Compose Multiplatform Wasm player,
//              framed over the screen.
//
//   node viewer_frontends.js --base http://127.0.0.1:8091 --token <admin token> \
//       --tap-app <app id> [--motion-app <app id>] [--runs 5] [--frontends picture,rc-stream,…] \
//       [--out build/viewer-frontends] [--evidence 1]
//
// Each app's session starts once; every run of every frontend then opens the viewer on it afresh,
// the browser's cache cleared, and measures:
//   startup    navigation to the first frame drawn: page, scripts, Wasm and the first screen;
//   static     a quiet screen: frames drawn and bytes received per second;
//   tap        (--tap-app) clicks on its button: from the pointerdown to the first frame drawn
//              after it, and to the last (the screen settled); bytes received for each;
//   scroll     (--motion-app) a drag up its list, from the top: frames drawn per second and bytes
//              while it moves;
//   animation  (--motion-app) its always-on animation: frames drawn per second, bytes per second;
//   cost       main-thread task time per second (Chrome's TaskDuration, the framed player's
//              included: it shares the page's thread) and the JS heap after the scenarios;
//   fidelity   the screen as each frontend drew it, next to the device's own screenshot taken
//              at once (the same state of the app), and the share of its pixels that differ.
// Bytes are what the page received on its sockets, split into the session socket (pictures and
// control) and the RC stream, plus the HTTP bodies fetched (`displayList.rc`, images, assets).
//
// Prints medians as markdown tables, and writes them with every run's numbers to --out.

'use strict';

const fs = require('fs');
const path = require('path');
const { chromium } = require('playwright');

function args() {
  const a = { runs: 5, frontends: 'picture,rc-fetch,rc-stream,cmp', out: 'build/viewer-frontends', taps: 5 };
  const argv = process.argv.slice(2);
  for (let i = 0; i < argv.length; i += 2) {
    const k = argv[i].replace(/^--/, '').replace(/-([a-z])/g, (_, c) => c.toUpperCase());
    a[k] = argv[i + 1];
  }
  a.runs = Number(a.runs);
  a.taps = Number(a.taps);
  a.frontends = String(a.frontends).split(',');
  if (!a.base || !a.token || (!a.tapApp && !a.motionApp)) {
    console.error('usage: viewer_frontends.js --base URL --token TOKEN --tap-app ID [--motion-app ID] [--runs N]');
    process.exit(2);
  }
  return a;
}

const RENDER = { picture: null, 'rc-fetch': 'rc', 'rc-stream': 'rc', cmp: 'cmp' };
const median = (xs) => {
  const v = xs.filter((x) => x != null && !Number.isNaN(x)).sort((p, q) => p - q);
  if (!v.length) return null;
  const m = v.length >> 1;
  return v.length % 2 ? v[m] : (v[m - 1] + v[m]) / 2;
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// In the page: what has been drawn so far, as a count and the latest draw's wall-clock time (ms
// since the epoch, so the framed player's clock and the page's compare).
async function drawn(page, frontend) {
  return page.evaluate((cmp) => {
    if (cmp) {
      const f = document.querySelector('.screen iframe.cmp');
      const w = f && f.contentWindow;
      const s = w && w.rcPlayerStream;
      if (!s) return { count: 0, at: 0 };
      return { count: s.drawn, at: s.drawnAt ? w.performance.timeOrigin + s.drawnAt : 0, documents: s.documents, changesets: s.changesets, errors: s.errors };
    }
    const f = window.simFrameStats || { painted: 0, paintedAt: 0 };
    const r = window.rcStreamStats || {};
    return { count: f.painted, at: f.paintedAt ? performance.timeOrigin + f.paintedAt : 0, documents: r.documents, changesets: r.changesets, fetched: r.fetched, errors: r.errors };
  }, frontend === 'cmp');
}

async function waitDrawn(page, frontend, beyond, timeoutMs) {
  const end = Date.now() + timeoutMs;
  for (;;) {
    const d = await drawn(page, frontend);
    if (d.count > beyond) return d;
    if (Date.now() > end) return null;
    await sleep(5);
  }
}

// Waits until nothing has been drawn for [quietMs]; the last draw.
async function settle(page, frontend, quietMs, maxMs) {
  const end = Date.now() + maxMs;
  let last = await drawn(page, frontend);
  let since = Date.now();
  while (Date.now() < end) {
    await sleep(20);
    const d = await drawn(page, frontend);
    if (d.count !== last.count) { last = d; since = Date.now(); }
    else if (Date.now() - since >= quietMs) break;
  }
  return last;
}

// The bytes the page received, by kind, from the DevTools protocol.
function wire(cdp) {
  const sockets = new Map();
  const requests = new Map();
  const totals = { session: 0, stream: 0, document: 0, images: 0, assets: 0 };
  const kindOf = (url) =>
    /displayList\.rcstream/.test(url) ? 'stream' : /\/ws(\?|$)/.test(url) ? 'session' : null;
  cdp.on('Network.webSocketCreated', (e) => sockets.set(e.requestId, kindOf(e.url) || 'session'));
  cdp.on('Network.webSocketFrameReceived', (e) => {
    const p = e.response.payloadData || '';
    // A binary frame's payload comes base64.
    const n = e.response.opcode === 2 ? Math.floor((p.length * 3) / 4) - (p.endsWith('==') ? 2 : p.endsWith('=') ? 1 : 0) : Buffer.byteLength(p);
    totals[sockets.get(e.requestId) || 'session'] += n;
  });
  cdp.on('Network.requestWillBeSent', (e) => requests.set(e.requestId, e.request.url));
  cdp.on('Network.loadingFinished', (e) => {
    const url = requests.get(e.requestId) || '';
    const kind = /displayList\.rc(\?|$)/.test(url) ? 'document' : /\/displayList\//.test(url) ? 'images' : 'assets';
    totals[kind] += e.encodedDataLength;
  });
  return {
    snapshot: () => Object.assign({}, totals),
    since: (s) => Object.fromEntries(Object.keys(totals).map((k) => [k, totals[k] - s[k]])),
  };
}

async function metrics(cdp) {
  const { metrics } = await cdp.send('Performance.getMetrics');
  return Object.fromEntries(metrics.map((m) => [m.name, m.value]));
}

async function screenBox(page) {
  const box = await page.locator('.device .screen').first().boundingBox();
  if (!box) throw new Error('no screen on the page');
  return box;
}

// Starts [app]'s session in [context] and returns its launch id, once a frame is drawn.
async function startSession(context, base, app) {
  const page = await context.newPage();
  await page.goto(base + '/simulator/' + app);
  await page.locator('.device.pending.phone button.go').click();
  if (!(await waitDrawn(page, 'picture', 0, 6 * 60_000))) throw new Error(app + ': no frame after 6 minutes');
  await settle(page, 'picture', 2000, 30_000);
  const launch = new URL(page.url()).searchParams.get('launch');
  if (!launch) throw new Error(app + ': the page has no launch id');
  await page.close();
  return launch;
}

async function openViewer(context, base, app, launch, frontend) {
  const page = await context.newPage();
  const cdp = await context.newCDPSession(page);
  await cdp.send('Network.enable');
  await cdp.send('Network.clearBrowserCache');
  await cdp.send('Performance.enable');
  const bytes = wire(cdp);
  if (frontend === 'rc-fetch') await page.route('**/rc-player/edit-stream/**', (r) => r.abort());
  // The pointerdown that starts a tap, timed on the page's clock.
  await page.addInitScript(() => {
    window.benchPointer = 0;
    window.addEventListener('pointerdown', (e) => { window.benchPointer = performance.timeOrigin + e.timeStamp; }, true);
  });
  const render = RENDER[frontend];
  const url = base + '/simulator/' + app + '?launch=' + encodeURIComponent(launch) + (render ? '&render=' + render : '');
  await page.goto(url);
  return { page, cdp, bytes };
}

async function runOnce(context, a, app, launch, frontend, kind, run) {
  const { page, cdp, bytes } = await openViewer(context, a.base, app, launch, frontend);
  const out = { app, frontend, run };
  try {
    const t0 = await page.evaluate(() => performance.timeOrigin);
    const first = await waitDrawn(page, frontend, 0, 120_000);
    if (!first) throw new Error('nothing drawn in 2 minutes');
    out.startupMs = first.at - t0;
    out.startupBytes = bytes.snapshot();
    await settle(page, frontend, 1500, 20_000);

    // Quiet (or, on the motion app, animating) screen.
    {
      const b = bytes.snapshot();
      const m0 = await metrics(cdp);
      const d0 = await drawn(page, frontend);
      const t = Date.now();
      await sleep(5000);
      const secs = (Date.now() - t) / 1000;
      const d1 = await drawn(page, frontend);
      const m1 = await metrics(cdp);
      const got = bytes.since(b);
      out[kind === 'tap' ? 'static' : 'animation'] = {
        fps: (d1.count - d0.count) / secs,
        bytesPerSec: (got.session + got.stream + got.document + got.images) / secs,
        streamBytesPerSec: (got.stream + got.document) / secs,
        mainThreadMsPerSec: ((m1.TaskDuration - m0.TaskDuration) * 1000) / secs,
      };
    }

    const box = await screenBox(page);
    if (kind === 'tap') {
      out.taps = [];
      for (let i = 0; i < a.taps; i++) {
        await settle(page, frontend, 800, 10_000);
        const b = bytes.snapshot();
        const m0 = await metrics(cdp);
        const before = await drawn(page, frontend);
        // The "Tap me" button of the datalayer sample: centred, at this height of its screen.
        await page.mouse.click(box.x + box.width / 2, box.y + box.height * (Number(a.tapY) || 0.515));
        const pointer = await page.evaluate(() => window.benchPointer);
        const firstAfter = await waitDrawn(page, frontend, before.count, 10_000);
        const last = await settle(page, frontend, 1000, 10_000);
        const m1 = await metrics(cdp);
        const got = bytes.since(b);
        out.taps.push({
          firstMs: firstAfter ? firstAfter.at - pointer : null,
          settledMs: last.count > before.count ? last.at - pointer : null,
          frames: last.count - before.count,
          bytes: got.session + got.stream + got.document + got.images,
          streamBytes: got.stream + got.document,
          mainThreadMs: (m1.TaskDuration - m0.TaskDuration) * 1000,
        });
      }
    } else {
      // Every run starts with the list at the top: runs share one session, and drags up alone
      // would reach the list's end, leaving later runs to measure only the spinner. Quick flings
      // down inside the list (on a phone, the screen's bottom strip, below the buttons), each far
      // past what the measured drag moves, then let it come to rest.
      {
        const x = box.x + box.width / 2;
        for (let f = 0; f < 12; f++) {
          await page.mouse.move(x, box.y + box.height * 0.84);
          await page.mouse.down();
          for (let i = 1; i <= 4; i++) await page.mouse.move(x, box.y + box.height * (0.84 + (0.14 * i) / 4));
          await page.mouse.up();
          await sleep(150);
        }
        await sleep(2000);
      }
      // A drag up the list, as a finger would: 400 ms, then watch until it settles.
      await settle(page, frontend, 300, 5000);
      const b = bytes.snapshot();
      const m0 = await metrics(cdp);
      const d0 = await drawn(page, frontend);
      const x = box.x + box.width / 2;
      const t = Date.now();
      await page.mouse.move(x, box.y + box.height * 0.85);
      await page.mouse.down();
      for (let i = 1; i <= 20; i++) {
        await page.mouse.move(x, box.y + box.height * (0.85 - (0.55 * i) / 20));
        await sleep(20);
      }
      await page.mouse.up();
      await sleep(1500);
      const secs = (Date.now() - t) / 1000;
      const d1 = await drawn(page, frontend);
      const m1 = await metrics(cdp);
      const got = bytes.since(b);
      out.scroll = {
        fps: (d1.count - d0.count) / secs,
        bytesPerSec: (got.session + got.stream + got.document + got.images) / secs,
        streamBytesPerSec: (got.stream + got.document) / secs,
        mainThreadMsPerSec: ((m1.TaskDuration - m0.TaskDuration) * 1000) / secs,
      };
    }
    const m = await metrics(cdp);
    out.jsHeapMB = m.JSHeapUsedSize / 1048576;
    out.counters = await drawn(page, frontend);
    if (run === 1) {
      await settle(page, frontend, 1500, 20_000);
      Object.assign(out, await capture(page, a, app, launch, frontend));
    }
  } catch (e) {
    out.error = String((e && e.message) || e);
  } finally {
    await page.close();
  }
  return out;
}

// The screen as drawn, inside its border, then the device's own screenshot at once: the two show
// the same state of the app, whatever earlier runs did to it (an animation may still move a little
// between them).
async function capture(page, a, app, launch, frontend) {
  const out = {};
  out.screenshot = path.join(a.out, `${app}-${frontend}.png`);
  out.reference = path.join(a.out, `${app}-${frontend}-device.png`);
  const inner = await page.locator('.device .screen').first().evaluate((e) => {
    const r = e.getBoundingClientRect(), c = getComputedStyle(e);
    const l = parseFloat(c.borderLeftWidth), t = parseFloat(c.borderTopWidth);
    return { x: r.x + l, y: r.y + t, width: e.clientWidth, height: e.clientHeight };
  });
  await page.screenshot({ path: out.screenshot, clip: inner });
  // This run's own session: the context holds every app's.
  const png = await page.evaluate(async (id) => {
    const l = JSON.parse(localStorage.getItem('sim-launch:' + id) || 'null');
    if (!l) return null;
    const r = await fetch(l.statusPath + '/screenshot', { headers: { 'X-Simulator-Session-Secret': l.secret } });
    if (!r.ok) return null;
    const b = new Uint8Array(await r.arrayBuffer());
    let s = '';
    for (let j = 0; j < b.length; j += 0x8000) s += String.fromCharCode.apply(null, b.subarray(j, j + 0x8000));
    return btoa(s);
  }, launch);
  if (png) fs.writeFileSync(out.reference, Buffer.from(png, 'base64'));
  else delete out.reference;
  return out;
}

// `--evidence 1`: the fidelity captures alone, at deviceScaleFactor 2 as the repository's visual
// evidence is taken; the timings are measured at 1 (a HiDPI page draws more pixels, which would
// weigh on the frontends that draw in the page and not on the pictures).
async function evidence(a) {
  const browser = await chromium.launch();
  const context = await browser.newContext({
    viewport: { width: 1280, height: 900 },
    deviceScaleFactor: 2,
    extraHTTPHeaders: { 'X-Simulator-Admin-Token': a.token },
  });
  const rows = [];
  for (const app of [a.tapApp, a.motionApp].filter(Boolean)) {
    const launch = await startSession(context, a.base, app);
    for (const frontend of a.frontends) {
      const { page } = await openViewer(context, a.base, app, launch, frontend);
      try {
        if (!(await waitDrawn(page, frontend, 0, 120_000))) throw new Error('nothing drawn in 2 minutes');
        await settle(page, frontend, 1500, 20_000);
        const shot = await capture(page, a, app, launch, frontend);
        const diff = shot.reference ? (100 * (await pixelDiff(browser, shot.reference, shot.screenshot))).toFixed(1) + '%' : '–';
        rows.push([app, frontend, diff]);
      } catch (e) {
        rows.push([app, frontend, 'error: ' + ((e && e.message) || e)]);
      } finally {
        await page.close();
      }
      console.error(rows[rows.length - 1].join(' '));
    }
  }
  console.log(table('fidelity at deviceScaleFactor 2', ['app', 'frontend', "pixels differing from the device's screenshot"], rows));
  await browser.close();
}

// The share of [image]'s pixels that differ from [reference]'s by more than a little, per channel.
async function pixelDiff(browser, reference, image) {
  const page = await browser.newPage();
  try {
    const load = (f) => 'data:image/png;base64,' + fs.readFileSync(f).toString('base64');
    return await page.evaluate(async ([r, i]) => {
      const img = (src) => new Promise((ok, no) => { const m = new Image(); m.onload = () => ok(m); m.onerror = no; m.src = src; });
      const [a, b] = await Promise.all([img(r), img(i)]);
      const w = Math.min(a.width, b.width), h = Math.min(a.height, b.height);
      const px = (m) => { const c = document.createElement('canvas'); c.width = w; c.height = h; const x = c.getContext('2d'); x.drawImage(m, 0, 0, w, h); return x.getImageData(0, 0, w, h).data; };
      const p = px(a), q = px(b);
      let diff = 0;
      for (let k = 0; k < p.length; k += 4) {
        if (Math.abs(p[k] - q[k]) > 24 || Math.abs(p[k + 1] - q[k + 1]) > 24 || Math.abs(p[k + 2] - q[k + 2]) > 24) diff++;
      }
      return diff / (w * h);
    }, [load(reference), load(image)]);
  } finally {
    await page.close();
  }
}

function table(title, header, rows) {
  const lines = [`### ${title}`, '', '| ' + header.join(' | ') + ' |', '|' + header.map(() => '---').join('|') + '|'];
  for (const r of rows) lines.push('| ' + r.join(' | ') + ' |');
  return lines.join('\n') + '\n';
}
const fmt = (x, d = 0) => (x == null ? '–' : Number(x).toFixed(d));
const kb = (x) => (x == null ? '–' : (x / 1024).toFixed(1));

async function main() {
  const a = args();
  fs.mkdirSync(a.out, { recursive: true });
  if (a.evidence) return evidence(a);
  const browser = await chromium.launch();
  const context = await browser.newContext({
    viewport: { width: 1280, height: 900 },
    extraHTTPHeaders: { 'X-Simulator-Admin-Token': a.token },
  });
  const results = [];
  const apps = [];
  if (a.tapApp) apps.push([a.tapApp, 'tap']);
  if (a.motionApp) apps.push([a.motionApp, 'motion']);
  for (const [app, kind] of apps) {
    const launch = await startSession(context, a.base, app);
    console.error(`${app}: session ${launch} live`);
    for (let run = 1; run <= a.runs; run++) {
      // Interleaved, so a drift in the service or the device affects every frontend alike.
      for (const frontend of a.frontends) {
        const r = await runOnce(context, a, app, launch, frontend, kind, run);
        console.error(`${app} ${frontend} #${run}: ${r.error || 'startup ' + fmt(r.startupMs) + ' ms'}`);
        results.push(r);
      }
    }
  }
  const by = (app, f) => results.filter((r) => r.app === app && r.frontend === f && !r.error);
  let md = '';
  for (const [app, kind] of apps) {
    const fs_ = a.frontends;
    md += table(`${app}: startup (median of ${a.runs})`, ['frontend', 'first frame ms', 'assets KB', 'first screen KB'],
      fs_.map((f) => { const rs = by(app, f); return [f, fmt(median(rs.map((r) => r.startupMs))), kb(median(rs.map((r) => r.startupBytes.assets))), kb(median(rs.map((r) => r.startupBytes.session + r.startupBytes.stream + r.startupBytes.document + r.startupBytes.images)))]; }));
    if (kind === 'tap') {
      md += table(`${app}: quiet screen`, ['frontend', 'frames/s', 'bytes/s', 'main thread ms/s'],
        fs_.map((f) => { const rs = by(app, f); return [f, fmt(median(rs.map((r) => r.static.fps)), 1), fmt(median(rs.map((r) => r.static.bytesPerSec))), fmt(median(rs.map((r) => r.static.mainThreadMsPerSec)), 1)]; }));
      md += table(`${app}: a tap (median of ${a.runs} × ${a.taps})`, ['frontend', 'tap → first pixels ms', 'tap → settled ms', 'frames', 'KB received', 'of it the screen KB', 'main thread ms'],
        fs_.map((f) => { const ts = by(app, f).flatMap((r) => r.taps); return [f, fmt(median(ts.map((t) => t.firstMs))), fmt(median(ts.map((t) => t.settledMs))), fmt(median(ts.map((t) => t.frames))), kb(median(ts.map((t) => t.bytes))), kb(median(ts.map((t) => t.streamBytes))), fmt(median(ts.map((t) => t.mainThreadMs)), 1)]; }));
    } else {
      for (const scene of ['animation', 'scroll']) {
        md += table(`${app}: ${scene}`, ['frontend', 'frames/s', 'KB/s received', 'of it the screen KB/s', 'main thread ms/s'],
          fs_.map((f) => { const rs = by(app, f); return [f, fmt(median(rs.map((r) => r[scene].fps)), 1), kb(median(rs.map((r) => r[scene].bytesPerSec))), kb(median(rs.map((r) => r[scene].streamBytesPerSec))), fmt(median(rs.map((r) => r[scene].mainThreadMsPerSec)), 1)]; }));
      }
    }
    const rows = [];
    for (const f of fs_) {
      const shot = path.join(a.out, `${app}-${f}.png`);
      const ref = path.join(a.out, `${app}-${f}-device.png`);
      const heap = fmt(median(by(app, f).map((r) => r.jsHeapMB)), 1);
      const diff = fs.existsSync(ref) && fs.existsSync(shot) ? (100 * (await pixelDiff(browser, ref, shot))).toFixed(1) + '%' : '–';
      rows.push([f, heap, diff]);
    }
    md += table(`${app}: memory and fidelity`, ['frontend', 'JS heap MB', "pixels differing from the device's screenshot"], rows);
    const errors = results.filter((r) => r.app === app && r.error);
    if (errors.length) md += '\nErrors: ' + errors.map((r) => `${r.frontend} #${r.run}: ${r.error}`).join('; ') + '\n';
  }
  fs.writeFileSync(path.join(a.out, 'results.json'), JSON.stringify(results, null, 2));
  fs.writeFileSync(path.join(a.out, 'results.md'), md);
  console.log(md);
  await browser.close();
}

main().catch((e) => { console.error(e); process.exit(1); });
