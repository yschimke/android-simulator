// Chromium timings for display_list_benchmark.py: for each job ({frame, png}), the display list's
// prepare (decoding its images and rasters) and draw at 1x and 2x with displaylist.js, against the
// screenshot's decode and its draw scaled to the same canvas. Each draw is followed by a one-pixel
// readback, so the time includes rasterising it. Then how far the two differ: the share of pixels
// where the display list drawn at 1x and the screenshot differ in a channel by more than 48.
//
//   node display_list_draw.js <displaylist.js> <jobs.json> <runs>   → JSON array on stdout
const fs = require('fs');
const { chromium } = require('playwright');

(async () => {
  const [renderer, jobsPath, runsArg] = process.argv.slice(2);
  const jobs = JSON.parse(fs.readFileSync(jobsPath, 'utf8'));
  const runs = Number(runsArg || 10);
  const browser = await chromium.launch();
  const page = await browser.newPage();
  await page.setContent('<!doctype html><body></body>');
  await page.addScriptTag({ content: fs.readFileSync(renderer, 'utf8') });
  const results = [];
  for (const job of jobs) {
    const frame = fs.readFileSync(job.frame, 'utf8');
    const png = fs.readFileSync(job.png).toString('base64');
    results.push(
      await page.evaluate(
        async ({ frameText, png, runs }) => {
          const median = (values) => {
            const sorted = [...values].sort((a, b) => a - b);
            return sorted[Math.floor(sorted.length / 2)];
          };
          const frame = JSON.parse(frameText);
          const canvasAt = (scale) => {
            const canvas = document.createElement('canvas');
            canvas.width = Math.round(frame.width * scale);
            canvas.height = Math.round(frame.height * scale);
            return canvas.getContext('2d', { willReadFrequently: false });
          };
          const flush = (ctx) => ctx.getImageData(0, 0, 1, 1);
          const time = (fn) => {
            const start = performance.now();
            fn();
            return performance.now() - start;
          };

          const prepares = [];
          let renderer;
          for (let i = 0; i < runs; i++) {
            renderer = new DisplayListRenderer();
            const start = performance.now();
            await renderer.prepare(frame);
            prepares.push(performance.now() - start);
          }
          const draws = {};
          for (const scale of [1, 2]) {
            const ctx = canvasAt(scale);
            renderer.draw(ctx, frame, scale);
            flush(ctx);
            const times = [];
            for (let i = 0; i < runs; i++) {
              times.push(
                time(() => {
                  ctx.clearRect(0, 0, ctx.canvas.width, ctx.canvas.height);
                  renderer.draw(ctx, frame, scale);
                  flush(ctx);
                }),
              );
            }
            draws[scale] = median(times);
          }

          const bytes = Uint8Array.from(atob(png), (ch) => ch.charCodeAt(0));
          const decodes = [];
          let bitmap;
          for (let i = 0; i < runs; i++) {
            const start = performance.now();
            bitmap = await createImageBitmap(new Blob([bytes], { type: 'image/png' }));
            decodes.push(performance.now() - start);
          }
          const pngDraws = {};
          for (const scale of [1, 2]) {
            const ctx = canvasAt(scale);
            ctx.imageSmoothingQuality = 'high';
            const times = [];
            for (let i = 0; i <= runs; i++) {
              const ms = time(() => {
                ctx.clearRect(0, 0, ctx.canvas.width, ctx.canvas.height);
                ctx.drawImage(bitmap, 0, 0, ctx.canvas.width, ctx.canvas.height);
                flush(ctx);
              });
              if (i > 0) times.push(ms);
            }
            pngDraws[scale] = median(times);
          }
          // The display list at 1x against the screenshot, pixel by pixel, both on white.
          const pixelsOf = (draw) => {
            const ctx = canvasAt(1);
            ctx.fillStyle = '#fff';
            ctx.fillRect(0, 0, ctx.canvas.width, ctx.canvas.height);
            draw(ctx);
            return ctx.getImageData(0, 0, ctx.canvas.width, ctx.canvas.height).data;
          };
          const listed = pixelsOf((ctx) => renderer.draw(ctx, frame, 1));
          const shot = pixelsOf((ctx) =>
            ctx.drawImage(bitmap, 0, 0, ctx.canvas.width, ctx.canvas.height),
          );
          let differing = 0;
          for (let i = 0; i < shot.length; i += 4) {
            for (let c = 0; c < 3; c++) {
              if (Math.abs(shot[i + c] - listed[i + c]) > 48) {
                differing++;
                break;
              }
            }
          }
          return {
            differPct: (100 * differing) / (shot.length / 4),
            prepareMs: median(prepares),
            drawMs1: draws[1],
            drawMs2: draws[2],
            pngDecodeMs: median(decodes),
            pngDrawMs1: pngDraws[1],
            pngDrawMs2: pngDraws[2],
          };
        },
        { frameText: frame, png, runs },
      ),
    );
  }
  await browser.close();
  process.stdout.write(JSON.stringify(results));
})().catch((e) => {
  console.error(e);
  process.exit(1);
});
