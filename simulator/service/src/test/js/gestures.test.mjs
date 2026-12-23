// The viewer's gestures (`simulator-web/gestures.js`) on a clock of the test's own:
//   node --test simulator/service/src/test/js/gestures.test.mjs
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';

const source = readFileSync(new URL('../../main/resources/simulator-web/gestures.js', import.meta.url), 'utf8');
const { touchStream, isMouseWheel, trackpadDrag, wheelGlide, pinchZoom } = new Function(
  'performance', 'window', 'requestAnimationFrame', 'cancelAnimationFrame', source + '\nreturn SimGestures;',
)({ now: () => clock.now }, undefined, undefined, undefined);

/** A browser's timers and frames (one each 16 ms), run by hand. */
const clock = {
  now: 0, jobs: [], next: 1,
  reset() { this.now = 1000; this.jobs = []; },
  add(at, fn) { const id = this.next++; this.jobs.push({ id, at, fn }); return id; },
  drop(id) { this.jobs = this.jobs.filter((j) => j.id !== id); },
  to(t) {
    for (;;) {
      const due = this.jobs.filter((j) => j.at <= t).sort((a, b) => a.at - b.at)[0];
      if (!due) break;
      this.drop(due.id); this.now = Math.max(this.now, due.at); due.fn(this.now);
    }
    this.now = t;
  },
};
const timers = { setTimeout: (fn, ms) => clock.add(clock.now + ms, fn), clearTimeout: (id) => clock.drop(id) };
const raf = (fn) => clock.add((Math.floor(clock.now / 16) + 1) * 16, fn);
const unraf = (id) => clock.drop(id);

/** A 411 × 891 dp phone at 420 dpi, drawn at 0.8 of its dp. */
const metrics = () => ({ scale: 2.625 / 0.8, density: 2.625, w: 1080, h: 2340 });
const MIDDLE = { x: 540, y: 1170 };

function phone() {
  clock.reset();
  const sent = [];
  const stream = touchStream((m) => sent.push(m), raf, unraf);
  return { sent, stream, actions: () => sent.map((m) => m.action).filter((a, i, all) => a !== 'move' || all[i - 1] !== 'move') };
}
/** Wheel events of [deltas] down the page, one a frame. */
function swipe(drag, deltas, at = MIDDLE) {
  for (const dy of deltas) { clock.to(clock.now + 16); if (dy) drag.wheel(0, dy, at, clock.now); }
}
const momentum = (from) => { const out = []; for (let v = from; v >= 1; v *= 0.95) out.push(Math.round(v)); return out; };

test('a trackpad swipe drags the content as far as the fingers went', () => {
  const { sent, stream, actions } = phone();
  const drag = trackpadDrag(stream, metrics, timers);
  swipe(drag, [3, 6, 5, 7, 4, 6, 3, 2, 1, 1]);
  clock.to(clock.now + 500);
  assert.deepEqual(actions(), ['down', 'move', 'up']);
  const slop = 8 * 2.625 + 1;
  assert.ok(Math.abs(sent[0].y - sent.at(-1).y - slop - 38 * metrics().scale) < 0.2, JSON.stringify([sent[0], sent.at(-1)]));
  assert.equal(sent.at(-1).x, 540);
});

test('the finger lifts once the fingers have, and lets the momentum go by', () => {
  const { sent, stream, actions } = phone();
  const drag = trackpadDrag(stream, metrics, timers);
  const lifted = [4, 12, 22, 30, 34];
  const after = momentum(33);
  swipe(drag, lifted);
  const at = clock.now;
  swipe(drag, after);
  clock.to(clock.now + 500);
  assert.deepEqual(actions(), ['down', 'move', 'up']);
  assert.ok(sent.at(-1).t - at < 150, 'lifted ' + (sent.at(-1).t - at) + ' ms after the fingers');
});

test('momentum whose events share frames unevenly is still one gesture', () => {
  const { stream, actions } = phone();
  const drag = trackpadDrag(stream, metrics, timers);
  const uneven = momentum(33).flatMap((v, i) => (i % 7 === 5 ? [0] : i % 7 === 6 ? [2 * v] : [v]));
  swipe(drag, [4, 12, 22, 30, 34, ...uneven]);
  clock.to(clock.now + 500);
  assert.equal(actions().filter((a) => a === 'down').length, 1, actions().join());
});

test('fingers that stop the momentum stop the fling, without a click', () => {
  const { stream, actions } = phone();
  const drag = trackpadDrag(stream, metrics, timers);
  swipe(drag, [4, 12, 22, 30, 34, ...momentum(33).slice(0, 14)]);
  clock.to(clock.now + 500);
  assert.deepEqual(actions(), ['down', 'move', 'up', 'down', 'cancel']);
});

test('a second swipe during the momentum takes hold at once', () => {
  const { sent, stream, actions } = phone();
  const drag = trackpadDrag(stream, metrics, timers);
  swipe(drag, [4, 12, 22, 30, 34, ...momentum(33).slice(0, 12), 2, 5, 9, 14, 20, 26]);
  clock.to(clock.now + 500);
  assert.deepEqual(actions(), ['down', 'move', 'up', 'down', 'move', 'up']);
  // The list is still flinging, so it takes the finger with no slop to cross.
  const again = sent.slice(sent.findLastIndex((m) => m.action === 'down'));
  assert.ok(Math.abs(again[0].y - again.at(-1).y - 76 * metrics().scale) < 0.2);
});

test('a long swipe runs past the edge of the screen on one finger', () => {
  const { sent, stream, actions } = phone();
  const drag = trackpadDrag(stream, metrics, timers);
  swipe(drag, Array.from({ length: 60 }, (_, i) => 14 + (i % 3) * 4));
  clock.to(clock.now + 500);
  assert.deepEqual(actions(), ['down', 'move', 'up']);
  assert.ok(sent.at(-1).y < 0);
});

test('a wheel turned a notch moves the content as a web page moves', () => {
  clock.reset();
  let total = 0, steps = 0;
  const glide = wheelGlide((p, v) => { total += v; steps++; }, metrics, raf);
  glide.wheel(0, 100, MIDDLE, clock.now);
  clock.to(clock.now + 600);
  assert.ok(Math.abs(total * 64 * 2.625 + 100 * metrics().scale) < 2, 'moved ' + total);
  assert.ok(steps > 4, steps + ' steps');
});

test('a mouse is told from a trackpad', () => {
  const wheel = (deltaY, wheelDeltaY, deltaMode = 0) => ({ deltaX: 0, deltaY, wheelDeltaX: 0, wheelDeltaY, deltaMode });
  assert.ok(isMouseWheel(wheel(100, -120)), 'Windows');
  assert.ok(isMouseWheel(wheel(3, -120, 1)), 'Firefox');
  assert.ok(isMouseWheel(wheel(4.000244140625, -12)), 'a Mac');
  assert.ok(!isMouseWheel(wheel(40, -120)), 'a Mac trackpad');
  assert.ok(!isMouseWheel(wheel(7, -21)), 'a Mac trackpad');
  assert.ok(!isMouseWheel(wheel(2.5, -3)), 'a Windows touchpad');
});

const span = (m) => Math.hypot(m.pointers[1].x - m.pointers[0].x, m.pointers[1].y - m.pointers[0].y);

test('a pinch spreads two fingers about the cursor, and lifts both', () => {
  const { sent, stream, actions } = phone();
  const pinch = pinchZoom(stream, metrics, raf, timers);
  const at = { x: 600, y: 900 };
  for (let i = 0; i < 10; i++) { clock.to(clock.now + 16); pinch.by(1.1, at, clock.now); }
  clock.to(clock.now + 800);
  assert.deepEqual(actions(), ['down', 'pointerDown', 'move', 'pointerUp', 'up']);
  const moves = sent.filter((m) => m.action === 'move');
  assert.ok(Math.abs(span(moves.at(-1)) / span(sent[1]) - 1.1 ** 10) < 0.02);
  for (const m of moves) assert.ok(Math.abs((m.pointers[0].x + m.pointers[1].x) / 2 - at.x) < 0.2);
  assert.equal(stream.count, 0);
});

test('closing a pinch far takes hold again rather than meeting in the middle', () => {
  const { sent, stream } = phone();
  const pinch = pinchZoom(stream, metrics, raf, timers);
  for (let i = 0; i < 20; i++) { clock.to(clock.now + 16); pinch.by(0.9, MIDDLE, clock.now); }
  clock.to(clock.now + 800);
  assert.ok(sent.filter((m) => m.action === 'pointerDown').length > 1);
  let scale = 1, from = 0;
  for (const m of sent) {
    if (m.action === 'pointerDown') from = span(m);
    if (m.action === 'pointerUp') scale *= span(m) / from;
    if (m.pointers?.length === 2) assert.ok(span(m) >= 170 * 2.625, 'no narrower than Android takes');
  }
  assert.ok(Math.abs(scale - 0.9 ** 20) < 0.01, 'closed to ' + scale);
});

test('real fingers keep their ids as others lift', () => {
  const { sent, stream } = phone();
  stream.down(7, { x: 1, y: 1 }, 1); stream.down(9, { x: 5, y: 5 }, 2);
  stream.up(7, { x: 1, y: 1 }, 3); stream.move(9, { x: 6, y: 6 }, 4); stream.up(9, { x: 6, y: 6 }, 5);
  assert.deepEqual(sent.map((m) => m.action), ['down', 'pointerDown', 'pointerUp', 'move', 'up']);
  assert.deepEqual(sent[2].pointers.map((p) => p.id), [0, 1]);
  assert.equal(sent[2].pointerIndex, 0);
  assert.deepEqual(sent.at(-1).pointers, [{ id: 1, x: 6, y: 6 }]);
});

test('one finger sends the samples a frame merged', () => {
  const { sent, stream } = phone();
  stream.down('a', { x: 0, y: 0 }, 1);
  stream.move('a', { x: 0, y: 1 }, 2); stream.move('a', { x: 0, y: 2 }, 3); stream.up('a', { x: 0, y: 2 }, 4);
  assert.deepEqual(sent[1], { action: 'move', x: 0, y: 2, t: 3, history: [[0, 1, 2]] });
});

test('a cancelled gesture leaves none of its samples to the next', () => {
  const { sent, stream } = phone();
  stream.down('a', { x: 0, y: 0 }, 1);
  stream.move('a', { x: 0, y: 1 }, 2); stream.move('a', { x: 0, y: 2 }, 3); stream.cancel(4);
  stream.down('b', { x: 50, y: 50 }, 5); stream.move('b', { x: 50, y: 51 }, 6); stream.up('b', { x: 50, y: 51 }, 7);
  assert.deepEqual(sent.map((m) => m.action), ['down', 'cancel', 'down', 'move', 'up']);
  assert.equal(sent[3].history, undefined);
});

test('a trackpad swipe without end never leaves the coordinates the service takes', () => {
  for (const way of [1, -1]) {
    const { sent, stream, actions } = phone();
    const drag = trackpadDrag(stream, metrics, timers);
    swipe(drag, Array(80).fill(way * 120));
    clock.to(clock.now + 500);
    assert.ok(sent.every((m) => m.y >= -8192 && m.y <= 16384), JSON.stringify(sent.map((m) => m.y)));
    assert.equal(actions().filter((a) => a === 'down').length, actions().filter((a) => a === 'up').length);
    assert.ok(actions().filter((a) => a === 'down').length > 1, 'it takes hold again');
  }
});
