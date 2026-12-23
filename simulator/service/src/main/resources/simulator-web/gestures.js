// The viewer's hands on a device's screen: what a person does over its picture, as the fingers a
// touchscreen reports. `viewer.js` wires it to each screen; nothing here knows the page.
//
//   touchStream   the fingers now on the screen, as `touch` commands: one, or several
//   trackpadDrag  two fingers on a trackpad, as one finger dragging the content under the cursor
//   wheelGlide    a mouse wheel's notches, spread over a few frames
//   pinchZoom     a trackpad pinch (or Ctrl and the wheel), as two fingers either side of the cursor
//
// Android itself turns a touchpad's two-finger swipe and pinch into fingers on the screen, for the
// same reason: every app already answers a finger, with its own fling, overscroll and paging, while
// few answer a pointer's scroll in full.
const SimGestures = (() => {
  /** The most samples one move carries in its `history`, as the server allows. */
  const HISTORY = 32;
  /** How far a finger moves before an app takes it for a drag (ViewConfiguration's touch slop). */
  const SLOP_DP = 8;
  /** One notch of `scroll`, as every Android scrollable takes it (the scroll factor). */
  const NOTCH_DP = 64;
  /** The coordinates the server takes; a drag may run off the screen, but not past these. */
  const MIN_AT = -8000, MAX_AT = 16000;

  const tenth = (v) => Math.round(v * 10) / 10;
  const clamp = (v, lo, hi) => Math.max(lo, Math.min(hi, v));

  /**
   * The fingers on one screen. [emit] sends a `touch` command's arguments. Moves are batched to one
   * a frame, each sample with the time the browser saw it (`t`), so the simulator spaces them as the
   * finger moved and not as they arrived, and a fling keeps its speed. Only a single finger's move
   * carries the samples its frame merged (`history`).
   */
  function touchStream(emit, raf = requestAnimationFrame, unraf = cancelAnimationFrame) {
    let fingers = [], several = false, pending = null, history = [], frame = 0;
    const args = (action, t, index) => {
      const m = { action, x: tenth(fingers[0].x), y: tenth(fingers[0].y), t: tenth(t) };
      if (several) m.pointers = fingers.map((f) => ({ id: f.id, x: tenth(f.x), y: tenth(f.y) }));
      if (index !== undefined) m.pointerIndex = index;
      return m;
    };
    const flush = () => {
      if (frame) { unraf(frame); frame = 0; }
      if (!pending) return;
      if (history.length) pending.history = history.map((p) => [p.x, p.y, p.t]);
      const m = pending; pending = null; history = [];
      emit(m);
    };
    const find = (key) => fingers.findIndex((f) => f.key === key);
    return {
      flush,
      get count() { return fingers.length; },
      has: (key) => find(key) >= 0,
      down(key, p, t) {
        if (find(key) >= 0 || fingers.length >= 10) return;
        flush();
        let id = 0; while (fingers.some((f) => f.id === id)) id++;
        fingers.push({ key, id, x: p.x, y: p.y });
        if (fingers.length === 1) { several = false; emit(args('down', t)); return; }
        several = true; emit(args('pointerDown', t, fingers.length - 1));
      },
      move(key, p, t) {
        const f = fingers[find(key)]; if (!f) return;
        f.x = p.x; f.y = p.y;
        if (pending && !several) { history.push(pending); if (history.length > HISTORY) history.shift(); }
        pending = args('move', t);
        if (!frame) frame = raf(() => { frame = 0; flush(); });
      },
      up(key, p, t) {
        const i = find(key); if (i < 0) return;
        flush();
        if (p) { fingers[i].x = p.x; fingers[i].y = p.y; }
        emit(fingers.length > 1 ? args('pointerUp', t, i) : args('up', t));
        fingers.splice(i, 1);
      },
      /** The whole gesture is off: the app sees it cancelled, and nothing is clicked or flung. */
      cancel(t) {
        if (!fingers.length) return;
        pending = null; history = []; flush();
        emit(args('cancel', t));
        fingers = [];
      },
    };
  }

  /**
   * Whether a wheel event is a mouse's wheel, turned a notch at a time, rather than a trackpad's
   * fingers. No browser says; what differs is `wheelDelta`: a mouse's is whole notches of 120, and a
   * Mac's trackpad's is exactly three times its delta. A Mac's mouse has deltas of its own, multiples
   * of 4.000244140625. Either guess scrolls; it only decides which way.
   */
  function isMouseWheel(e) {
    if (e.deltaMode) return true;
    const vertical = Math.abs(e.deltaY) >= Math.abs(e.deltaX);
    const d = vertical ? e.deltaY : e.deltaX;
    const notches = (vertical ? e.wheelDeltaY : e.wheelDeltaX) || 0;
    if (notches && notches % 120 === 0 && notches !== -3 * d) return true;
    const mac = d / 4.000244140625;
    return !Number.isInteger(d) && Math.abs(mac - Math.round(mac)) < 1e-6;
  }

  /** How long Android's fling runs from [speed] dp a second, in ms (OverScroller's spline). */
  function flingMillis(speed) {
    const friction = 0.015 * 9.80665 * 39.37 * 160 * 0.84;
    return speed < 50 ? 0 : 1000 * Math.exp(Math.log((0.35 * speed) / friction) / 1.358);
  }

  /**
   * Two fingers on a trackpad as one on the screen: it goes down at the cursor, follows the trackpad
   * one to one, past the screen's edge if it must, and lifts when they do, so the app flings by its
   * own physics.
   *
   * A Mac or Windows trackpad goes on sending events after its fingers lift, slowing down: the
   * page's own momentum. No event says so, and following it would hold the finger on the screen for
   * a second or more, so a pager would not settle nor an overscroll spring back. Once the events
   * slow as momentum does, the finger lifts at that speed and the rest are let go by, until they
   * stop or a new swipe begins. Fingers put down to stop the momentum stop it at once, and so stop
   * the app's fling too.
   *
   * [stream] is the screen's fingers. [metrics] gives `{ scale, density }`: the display's pixels a
   * CSS pixel, and its density.
   */
  function trackpadDrag(stream, metrics, timers = window) {
    const KEY = 'trackpad';
    let state = 'idle', at = null, from = null, samples = [], held = { x: 0, y: 0 }, timer = 0;
    let coast = null, flingUntil = 0, lastT = 0;
    const later = (fn, ms) => { timers.clearTimeout(timer); timer = timers.setTimeout(fn, ms); };
    /** The fingers' speed now, in CSS pixels a millisecond. */
    const speed = () => {
      const list = samples.filter((s) => s.t > lastT - 50);
      return list.length < 2 ? 0 : list.reduce((n, s) => n + Math.hypot(s.dx, s.dy), 0) / 50;
    };
    /**
     * Slowing as momentum does, over the last 80 ms: each event no faster than the one before, and
     * the speed falling by a part each moment that is neither a hand's stop nor its steady pull.
     */
    const isMomentum = (t) => {
      const list = [];
      for (let i = samples.length - 1; i > 0 && samples[i].t > t - 80; i--) {
        const { dx, dy } = samples[i], ms = samples[i].t - samples[i - 1].t;
        if (ms <= 0) return false;
        list.unshift({ size: Math.hypot(dx, dy), ms });
      }
      const span = (part) => part.reduce((n, s) => n + s.ms, 0);
      if (list.length < 4 || span(list) < 60) return false;
      if (list.some((s, i) => i > 0 && s.size / s.ms > (list[i - 1].size + 1) / list[i - 1].ms * 1.05)) return false;
      const rate = (part) => part.reduce((n, s) => n + s.size, 0) / span(part);
      const half = list.length >> 1, before = list.slice(0, half), now = list.slice(half);
      const lasts = span(list) / 2 / Math.log(rate(before) / rate(now));
      return rate(now) > 0.25 && lasts > 100 && lasts < 1500;
    };
    const lift = (t) => {
      const v = speed() * metrics().scale / metrics().density * 1000;
      stream.up(KEY, null, t);
      flingUntil = t + flingMillis(v);
      state = 'idle'; held = { x: 0, y: 0 }; samples = [];
    };
    const silent = () => {
      if (state === 'drag') { lift(lastT + 1); return; }
      if (state !== 'coast') return;
      // Momentum runs down to nothing by itself; cut short, it was stopped by a hand.
      state = 'idle';
      if (coast.step > 5 && lastT < flingUntil && !stream.count) {
        stream.down(KEY, from, lastT + 1); stream.cancel(lastT + 2); flingUntil = 0;
      }
    };
    function wheel(dx, dy, p, t) {
      const size = Math.hypot(dx, dy);
      if (state === 'coast') {
        const along = dx * coast.dx + dy * coast.dy;
        // Momentum neither gathers speed, turns back nor drops at once: fingers down again do.
        // By the frame, as one sometimes has two of the trackpad's events and the one before none.
        const step = size * 16 / clamp(t - lastT, 14, 60);
        const goesOn = step <= coast.step * 1.3 + 2 && (coast.step < 6 || step > coast.step * 0.35);
        if (t - lastT < 150 && goesOn && (along > 0 || size < 2)) {
          coast.step = coast.step * 0.7 + step * 0.3; lastT = t; later(silent, 90);
          return;
        }
        state = 'idle';
      }
      const { scale, density } = metrics();
      const since = t - lastT;
      lastT = t;
      if (state === 'idle') {
        if (stream.count) return;
        // A pixel or two first, to know which way.
        held.x += dx; held.y += dy;
        later(() => { held = { x: 0, y: 0 }; }, 300);
        const far = Math.hypot(held.x, held.y);
        if (far < 2) return;
        from = p; at = { x: p.x, y: p.y };
        stream.down(KEY, at, t);
        // The app lets a drag's first 8 dp go by, to tell it from a tap. That is right for a finger,
        // but a trackpad's swipe is no tap, so the finger starts that far along and the content
        // moves with the first event. A list still flinging takes the finger at once: no head start.
        if (t >= flingUntil) {
          const slop = SLOP_DP * density + 1;
          const sideways = Math.abs(held.x) > Math.abs(held.y);
          if (sideways) at.x -= Math.sign(held.x) * slop; else at.y -= Math.sign(held.y) * slop;
        }
        dx = held.x; dy = held.y; state = 'drag'; samples = [];
      }
      // Within what the service takes: a finger lifted outside of it would be refused, and stay down.
      at.x = clamp(at.x - dx * scale, MIN_AT, MAX_AT); at.y = clamp(at.y - dy * scale, MIN_AT, MAX_AT);
      stream.move(KEY, at, t);
      samples.push({ dx, dy, t }); if (samples.length > 24) samples.shift();
      if (Math.min(at.x, at.y) <= MIN_AT || Math.max(at.x, at.y) >= MAX_AT) { lift(t); return; }
      if (isMomentum(t)) {
        coast = { dx, dy, step: size * 16 / clamp(since, 14, 60) }; lift(t); state = 'coast'; later(silent, 90);
        return;
      }
      // Some trackpads have no momentum: their events only stop. Fast ones that stop were a flick.
      later(silent, speed() > 0.4 ? 50 : 120);
    }
    return {
      wheel,
      get active() { return state !== 'idle'; },
      /** Another hand takes the screen. */
      cancel(t) {
        timers.clearTimeout(timer);
        if (state === 'drag') stream.cancel(t);
        state = 'idle'; held = { x: 0, y: 0 }; samples = []; flingUntil = 0;
      },
    };
  }

  /**
   * A mouse wheel's notches, let out over a few frames as a browser's smooth scrolling does, rather
   * than a jump each. [scroll] is given what each frame moves, in notches of the display's own
   * ([NOTCH_DP]): the content moves on screen as far as a web page would.
   */
  function wheelGlide(scroll, metrics, raf = requestAnimationFrame) {
    let left = { x: 0, y: 0 }, at = null, frame = 0, last = 0;
    const step = (now) => {
      frame = 0;
      const part = 1 - Math.exp(-clamp(now - last, 8, 50) / 40);
      last = now;
      const take = (v) => (Math.abs(v) < 2 ? v : v * part);
      const dx = take(left.x), dy = take(left.y);
      left.x -= dx; left.y -= dy;
      const { scale, density } = metrics();
      const notches = (d) => clamp(Math.round(d * scale / (NOTCH_DP * density) * 1000) / 1000, -50, 50);
      const v = notches(-dy), h = notches(dx);
      if (v || h) scroll(at, v, h);
      if (left.x || left.y) frame = raf(step);
    };
    return {
      wheel(dx, dy, p, t) {
        // Turned back: what is left of the other way is dropped.
        if (dx * left.x < 0) left.x = 0;
        if (dy * left.y < 0) left.y = 0;
        left.x += dx; left.y += dy; at = p;
        if (!frame) { last = t; frame = raf(step); }
      },
      cancel() { left = { x: 0, y: 0 }; },
    };
  }

  /**
   * A pinch at the cursor: two fingers either side of it, apart by as much as the pinch says. They
   * start close to spread and far apart to close. [metrics] also gives the display's size,
   * `{ w, h }`, which they start inside of; closing further than two fingers can, they lift and take
   * hold again, as a person's do.
   */
  function pinchZoom(stream, metrics, raf = requestAnimationFrame, timers = window) {
    const KEYS = ['pinch-0', 'pinch-1'];
    const WAYS = [[1, 0], [Math.SQRT1_2, Math.SQRT1_2], [Math.SQRT1_2, -Math.SQRT1_2], [0, 1]];
    let grip = null, target = 1, scale = 1, centre = null, frame = 0, last = 0, timer = 0, ending = false;
    const finger = (i, r) => {
      const s = i ? 1 : -1;
      return { x: clamp(grip.x + s * grip.way[0] * r, MIN_AT, MAX_AT), y: clamp(grip.y + s * grip.way[1] * r, MIN_AT, MAX_AT) };
    };
    const hold = (closing, t) => {
      const { w, h, density } = metrics();
      // Clear of the edges, where a swipe inwards is the system's Back.
      const edge = Math.min(30 * density, w / 8, h / 8);
      const inset = Math.min(edge + 60 * density, w / 2, h / 2);
      const x = clamp(centre.x, inset, w - inset), y = clamp(centre.y, inset, h - inset);
      const room = ([ux, uy]) => Math.min(
        ux ? Math.min(x - edge, w - edge - x) / Math.abs(ux) : Infinity,
        uy ? Math.min(y - edge, h - edge - y) / Math.abs(uy) : Infinity);
      const want = (closing ? 160 : 96) * density;
      const way = WAYS.find((u) => room(u) >= want) || WAYS.reduce((a, b) => (room(b) > room(a) ? b : a));
      const r = Math.min(want, room(way));
      // Android's ScaleGestureDetector takes no pinch narrower than 27 mm, 170 dp.
      grip = { x, y, way, r, from: scale, least: Math.min(88 * density, r * 0.6) };
      stream.down(KEYS[0], finger(0, r), t); stream.down(KEYS[1], finger(1, r), t);
    };
    const release = (t) => {
      stream.up(KEYS[1], null, t); stream.up(KEYS[0], null, t); grip = null;
    };
    const step = (now) => {
      frame = 0;
      if (!grip) return;
      const part = 1 - Math.exp(-clamp(now - last, 8, 50) / 25);
      last = now;
      scale = Math.abs(Math.log(target / scale)) < 0.002 ? target : scale * Math.pow(target / scale, part);
      let r = grip.r * scale / grip.from;
      if (r < grip.least) {
        scale = grip.from * grip.least / grip.r; r = grip.least;
        stream.move(KEYS[0], finger(0, r), now); stream.move(KEYS[1], finger(1, r), now);
        release(now); hold(true, now);
      } else {
        stream.move(KEYS[0], finger(0, r), now); stream.move(KEYS[1], finger(1, r), now);
      }
      if (scale !== target) frame = raf(step);
      else if (ending) release(now + 1);
    };
    const end = () => { if (!grip) return; ending = true; if (!frame) release(performance.now()); };
    return {
      /** The pinch grew by [factor] (below 1, it closed). It ends by itself when no more comes. */
      by(factor, p, t) {
        if (!(factor > 0) || !Number.isFinite(factor)) return;
        if (!grip) {
          if (stream.count || factor === 1) return;
          centre = p; target = scale = 1; ending = false; last = t; hold(factor < 1, t);
        }
        target = clamp(target * factor, 0.01, 100); ending = false;
        timers.clearTimeout(timer); timer = timers.setTimeout(end, 200);
        if (!frame) frame = raf(step);
      },
      end,
      get active() { return !!grip; },
      cancel(t) { timers.clearTimeout(timer); if (grip) { grip = null; stream.cancel(t); } },
    };
  }

  return { touchStream, isMouseWheel, trackpadDrag, wheelGlide, pinchZoom, flingMillis };
})();
