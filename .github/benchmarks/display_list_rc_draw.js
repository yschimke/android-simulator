// Chromium timings and fidelity for display_list_benchmark.py's experimental Remote Compose
// documents (`:simulator-displaylist-rc`): for each job ({doc, images, frame, png}), rc-players'
// TypeScript player loading the document (its images by URL, fetched from [images]) and drawing it,
// and how many pixels differ by more than 16 levels from displaylist.js drawing the
// same frame and from the screenshot (each composited over white). Drawn at 1x only: the document
// is in the display's pixels, and the player scales a document by its density, which stretches
// one in pixels unevenly (an open item).
//
// The player reads every bitmap as inline bytes (rc-players 4.5.2); the page teaches its paint
// context URLs, as the viewer's `?render=rc` does, keeping each image it has seen.
//
//   node display_list_rc_draw.js <bundle.js> <displaylist.js> <jobs.json> <runs>  → JSON on stdout
const fs = require('fs');
const path = require('path');
const { chromium } = require('playwright');

const TEACH = `
window.rcImages = new Map();
window.rcTeach = (player) => {
  const proto = Object.getPrototypeOf(player.paintContext);
  if (proto.rcUrlBitmaps) return false;
  const load = proto.loadBitmap;
  proto.loadBitmap = function (id, encoding, type, w, h, bytes) {
    if (encoding !== 1) return load.call(this, id, encoding, type, w, h, bytes);
    if (this.bitmapPromises.has(id)) return;
    const url = new TextDecoder().decode(bytes);
    let image = rcImages.get(url);
    if (!image) {
      image = new Promise((resolve) => {
        const img = new Image();
        img.onload = () => resolve(img);
        img.onerror = () => resolve(null);
        img.src = url;
      });
      rcImages.set(url, image);
    }
    this.bitmapPromises.set(id, image.then((img) => { if (img) this.bitmapCache.set(id, img); }));
  };
  proto.rcUrlBitmaps = true;
  return true;
};`;

(async () => {
  const [bundle, renderer, jobsPath, runsArg] = process.argv.slice(2);
  const jobs = JSON.parse(fs.readFileSync(jobsPath, 'utf8'));
  const runs = Number(runsArg || 10);
  const browser = await chromium.launch();
  const page = await browser.newPage();
  let images = null;
  await page.route('http://bench.test/**', (route) => {
    const url = new URL(route.request().url());
    if (url.pathname === '/') return route.fulfill({ contentType: 'text/html', body: '<!doctype html><body></body>' });
    const file = path.join(images || '', path.basename(url.pathname));
    if (url.pathname.startsWith('/images/') && fs.existsSync(file)) {
      return route.fulfill({ contentType: 'image/png', body: fs.readFileSync(file) });
    }
    return route.fulfill({ status: 404 });
  });
  await page.goto('http://bench.test/');
  await page.addScriptTag({ content: fs.readFileSync(bundle, 'utf8') });
  await page.addScriptTag({ content: fs.readFileSync(renderer, 'utf8') });
  await page.addScriptTag({ content: TEACH });
  const results = [];
  for (const job of jobs) {
    images = job.images;
    results.push(
      await page.evaluate(
        async ({ doc, frameText, png, runs }) => {
          const median = (values) => [...values].sort((a, b) => a - b)[Math.floor(values.length / 2)];
          const frame = JSON.parse(frameText);
          const W = frame.width;
          const H = frame.height;
          const bytes = RC.base64ToArrayBuffer(doc);
          const canvas = document.createElement('canvas');
          canvas.width = W;
          canvas.height = H;
          const player = new RC.RcdPlayer(canvas);
          player.pause();
          player.setDensity(1);
          rcImages.clear();
          const coldStart = performance.now();
          await player.loadFromArrayBuffer(bytes);
          if (rcTeach(player)) await player.loadFromArrayBuffer(bytes);
          const loadColdMs = performance.now() - coldStart;
          const loads = [];
          for (let i = 0; i < runs; i++) {
            const start = performance.now();
            await player.loadFromArrayBuffer(bytes);
            loads.push(performance.now() - start);
          }
          const draws = [];
          for (let i = 0; i < runs; i++) {
            const start = performance.now();
            player.repaint();
            canvas.getContext('2d').getImageData(0, 0, 1, 1);
            draws.push(performance.now() - start);
          }
          player.repaint();
          const rc = canvas.getContext('2d').getImageData(0, 0, W, H).data;

          const dlCanvas = document.createElement('canvas');
          dlCanvas.width = W;
          dlCanvas.height = H;
          const dlRenderer = new DisplayListRenderer();
          await dlRenderer.prepare(frame);
          dlRenderer.draw(dlCanvas.getContext('2d'), frame, 1);
          const dl = dlCanvas.getContext('2d').getImageData(0, 0, W, H).data;

          const shotCanvas = document.createElement('canvas');
          shotCanvas.width = W;
          shotCanvas.height = H;
          const pngBytes = Uint8Array.from(atob(png), (ch) => ch.charCodeAt(0));
          shotCanvas.getContext('2d').drawImage(await createImageBitmap(new Blob([pngBytes], { type: 'image/png' })), 0, 0);
          const shot = shotCanvas.getContext('2d').getImageData(0, 0, W, H).data;

          const over = (d, i, k) => d[i + k] * (d[i + 3] / 255) + 255 * (1 - d[i + 3] / 255);
          const differing = (a, b) => {
            let n = 0;
            for (let i = 0; i < a.length; i += 4) {
              if ([0, 1, 2].some((k) => Math.abs(over(a, i, k) - over(b, i, k)) > 16)) n++;
            }
            return (100 * n) / (W * H);
          };
          return {
            rcLoadColdMs: loadColdMs,
            rcLoadMs: median(loads),
            rcDrawMs: median(draws),
            rcVsDisplayListPct: differing(rc, dl),
            rcVsScreenshotPct: differing(rc, shot),
            displayListVsScreenshotPct: differing(dl, shot),
          };
        },
        {
          doc: fs.readFileSync(job.doc).toString('base64'),
          frameText: fs.readFileSync(job.frame, 'utf8'),
          png: fs.readFileSync(job.png).toString('base64'),
          runs,
        },
      ),
    );
  }
  await browser.close();
  process.stdout.write(JSON.stringify(results));
})();
