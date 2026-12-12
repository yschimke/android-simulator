// displaylist/1 frames drawn with Canvas 2D: what the app drew, drawn again in the browser at the
// page's own scale, rather than a picture of it. The format is DisplayLists' (simulator-core); its
// reference renderer is DisplayLists.replay, and this one should draw what that one does.
//
//   const renderer = new DisplayListRenderer();
//   await renderer.prepare(frame);        // decodes the frame's new images
//   renderer.draw(canvas.getContext('2d'), frame, devicePixelRatio * zoom);
//
// Images a frame sends are kept by id for the frames after it, replaced when a frame sends an id
// again and forgotten once a frame has said no later frame uses them (`dropped`). A raster (a draw
// the format cannot describe) is an image too, by id: one whose pixels stay the same is sent once.
(function (root) {
  'use strict';

  const HUGE = 1e7;

  function argb(c) {
    const v = c >>> 0;
    return `rgba(${(v >>> 16) & 255},${(v >>> 8) & 255},${v & 255},${((v >>> 24) & 255) / 255})`;
  }

  // [l, t, r, b] sorted, as Android draws inverted bounds.
  function sorted(l, t, r, b) {
    return [Math.min(l, r), Math.min(t, b), Math.max(l, r), Math.max(t, b)];
  }

  // Android's gradients blend premultiplied colors and Chromium's canvas unpremultiplied ones: they
  // differ where a stop is translucent (Android's fade from white to transparent black stays white
  // as it fades; the canvas's grays). Spans between stops of different alpha are cut into steps
  // blended as Android blends them.
  const STEPS = 16;

  function channels(c) {
    const v = c >>> 0;
    return [(v >>> 24) & 255, (v >>> 16) & 255, (v >>> 8) & 255, v & 255];
  }

  function rgba([a, r, g, b]) {
    return `rgba(${Math.round(r)},${Math.round(g)},${Math.round(b)},${a / 255})`;
  }

  /** [from] to [to] at [t], blended premultiplied, as unpremultiplied [a, r, g, b]. */
  function premulMix(from, to, t) {
    const a = from[0] + (to[0] - from[0]) * t;
    if (a === 0) return [0, 0, 0, 0];
    const channel = (j) => (from[j] * from[0] + (to[j] * to[0] - from[j] * from[0]) * t) / a;
    return [a, channel(1), channel(2), channel(3)];
  }

  /** [shader] (a displaylist/1 gradient) as a CanvasGradient of [ctx], or null. */
  function gradient(ctx, shader) {
    const p = shader.p;
    let g;
    if (shader.t === 'linear') g = ctx.createLinearGradient(p[0], p[1], p[2], p[3]);
    else if (shader.t === 'radial') g = ctx.createRadialGradient(p[0], p[1], p[2], p[3], p[4], p[5]);
    else if (shader.t === 'sweep' && ctx.createConicGradient) g = ctx.createConicGradient(p[2], p[0], p[1]);
    else return null;
    const colors = shader.colors.map(channels);
    const n = colors.length;
    const stops = shader.stops || colors.map((_, i) => (n === 1 ? 0 : i / (n - 1)));
    for (let i = 0; i < n; i++) {
      g.addColorStop(stops[i], rgba(colors[i]));
      if (i + 1 < n && colors[i][0] !== colors[i + 1][0]) {
        for (let k = 1; k < STEPS; k++) {
          const t = k / STEPS;
          g.addColorStop(stops[i] + (stops[i + 1] - stops[i]) * t, rgba(premulMix(colors[i], colors[i + 1], t)));
        }
      }
    }
    return g;
  }

  async function decode(png) {
    const bytes = Uint8Array.from(atob(png), (ch) => ch.charCodeAt(0));
    return createImageBitmap(new Blob([bytes], { type: 'image/png' }));
  }

  /** The CSS family an app's own font is drawn in: its digest is URL-safe Base64, so it quotes. */
  function fontFamily(digest) {
    return `"dl-${digest}"`;
  }

  /**
   * Adds the font file [data] (Base64) to the page's fonts as [digest]'s family. Any weight draws
   * it as it is: a static file is already the weight the app drew in, and a variable one takes the
   * weight on its axis; nothing is synthesized. A font the browser refuses leaves its text in the
   * browser's default face.
   */
  async function loadFont(digest, data) {
    const fonts = typeof document !== 'undefined' ? document.fonts : globalThis.fonts;
    if (!fonts || typeof FontFace === 'undefined') return;
    try {
      const bytes = Uint8Array.from(atob(data), (ch) => ch.charCodeAt(0));
      const face = new FontFace(`dl-${digest}`, bytes, { weight: '1 1000' });
      fonts.add(await face.load());
    } catch (e) {
      /* drawn in the default face */
    }
  }

  /** The CSS family a Google Fonts family is drawn in, apart from any the page has by that name. */
  function googleFamily(family) {
    return `"gf-${family.replace(/["\\]/g, '')}"`;
  }

  /**
   * Adds [family]'s faces, as the host's Google Fonts cache lists them, that are not in [loaded]
   * (each `<weight>[i]`, added to it) to the page's fonts under {@link googleFamily}: each face at its own weight and style, so the browser picks the one the
   * app drew in. A family the host has no faces for leaves its text in the default face. The files
   * are kept by the browser's cache.
   */
  async function loadGoogleFamily(family, loaded) {
    const fonts = typeof document !== 'undefined' ? document.fonts : globalThis.fonts;
    if (!fonts || typeof FontFace === 'undefined' || typeof fetch === 'undefined') return;
    const base = '/fonts/google/' + encodeURIComponent(family.toLowerCase()) + '/';
    try {
      const response = await fetch(base + 'fonts.json', { credentials: 'same-origin' });
      if (!response.ok) return;
      const manifest = await response.json();
      const faces = ((manifest.families || [])[0] || {}).fonts || [];
      await Promise.all(faces.map(async (face) => {
        const key = (face.weight || 400) + (face.style === 'italic' ? 'i' : '');
        if (loaded.has(key)) return;
        loaded.add(key);
        const font = new FontFace(googleFamily(family).slice(1, -1),
          `url(${base}${encodeURIComponent(face.file)})`,
          { weight: String(face.weight || 400), style: face.style === 'italic' ? 'italic' : 'normal' });
        fonts.add(await font.load());
      }));
    } catch (e) {
      /* drawn in the default face */
    }
  }

  class DisplayListRenderer {
    constructor() {
      this.images = new Map();
      // An app's own fonts, by digest: each loaded once, from the frame that first carried it.
      this.fonts = new Map();
      // Google Fonts families text names, by name: each fetched once from the host's cache.
      this.google = new Map();
      // The ids the last frame said no later frame uses.
      this.dropped = [];
    }

    /** Decodes [frame]'s new images, before draw. */
    async prepare(frame) {
      for (const id of this.dropped) this.forget(String(id));
      this.dropped = frame.dropped || [];
      const work = [];
      for (const [id, image] of Object.entries(frame.images || {})) {
        work.push(
          decode(image.png).then((bitmap) => {
            this.forget(String(id));
            this.images.set(String(id), bitmap);
          }),
        );
      }
      for (const [digest, data] of Object.entries(frame.fonts || {})) {
        if (this.fonts.has(digest)) continue;
        this.fonts.set(digest, loadFont(digest, data));
      }
      // A family's faces as the host listed them, fetched again when text needs a face the last
      // listing lacked (the app downloaded its bold after its regular), once per face.
      const loads = [];
      for (const op of frame.ops || []) {
        const paint = op[0] === 'text' && op[4];
        if (!paint || !paint.google) continue;
        const want = (paint.weight || 400) + (paint.italic ? 'i' : '');
        let family = this.google.get(paint.google);
        if (!family) {
          family = { faces: new Set(), asked: new Set(), loading: null };
          this.google.set(paint.google, family);
        }
        if (family.faces.has(want) || family.asked.has(want)) continue;
        family.asked.add(want);
        family.loading = (family.loading || Promise.resolve())
          .then(() => loadGoogleFamily(paint.google, family.faces));
        loads.push(family.loading);
      }
      await Promise.all(work.concat([...this.fonts.values()], loads));
    }

    forget(id) {
      const bitmap = this.images.get(id);
      if (bitmap) bitmap.close();
      this.images.delete(id);
    }

    /** Draws [frame] onto [ctx], [scale] device pixels to one of the app's. */
    draw(ctx, frame, scale = 1) {
      const base = new DOMMatrix([scale, 0, 0, scale, 0, 0]);
      const width = ctx.canvas.width;
      const height = ctx.canvas.height;
      // Each save level: the matrix it restores to, and for a layer the context it draws back into.
      const stack = [];
      let current = ctx;
      let matrix = base;
      current.save();
      current.setTransform(matrix);

      const apply = (paint, fill, stroke) => {
        const style = paint.s || 'fill';
        const color = paint.c ?? 0xff000000;
        const alpha = ((color >>> 24) & 255) / 255;
        // A fill-and-stroke covers its shape once, as Android draws it: its coverage goes opaque
        // into a layer of its own, a gradient fills that coverage, and the layer is composited
        // with the paint's alpha. Drawn twice, a translucent overlap would darken.
        const once = style === 'fillStroke' && (alpha < 1 || !!paint.shader);
        const target = once ? new OffscreenCanvas(width, height).getContext('2d') : current;
        if (once) target.setTransform(current.getTransform());
        // A gradient takes the paint's alpha alone, as Android draws it.
        const shaded = paint.shader ? gradient(target, paint.shader) : null;
        const paintColor = once && shaded ? '#000' : shaded || argb(once ? color | 0xff000000 : color);
        const restoreAlpha = target.globalAlpha;
        target.globalAlpha = shaded && !once ? alpha : 1;
        if (style !== 'stroke') {
          target.fillStyle = paintColor;
          fill(target);
        }
        if (style !== 'fill') {
          target.strokeStyle = paintColor;
          // A hairline (width 0) is one device pixel wide.
          target.lineWidth = paint.w ? paint.w : 1 / scale;
          target.lineCap = paint.cap || 'butt';
          target.lineJoin = paint.join || 'miter';
          target.miterLimit = paint.miter ?? 4;
          stroke(target);
        }
        target.globalAlpha = restoreAlpha;
        if (once) {
          if (shaded) {
            target.globalCompositeOperation = 'source-in';
            target.fillStyle = shaded;
            target.fillRect(-HUGE, -HUGE, 2 * HUGE, 2 * HUGE);
          }
          current.save();
          current.setTransform(1, 0, 0, 1, 0, 0);
          current.globalAlpha = alpha;
          current.drawImage(target.canvas, 0, 0);
          current.restore();
        }
      };
      const shape = (path, paint, fillRule) =>
        apply(
          paint,
          (c) => c.fill(path, fillRule),
          (c) => (paint.w ? c.stroke(path) : hairline(c, path)),
        );
      // A hairline is one device pixel wide whatever the recorded transform: the path is taken
      // into device space and stroked there.
      const hairline = (c, path) => {
        const device = new Path2D();
        device.addPath(path, c.getTransform());
        c.save();
        c.setTransform(1, 0, 0, 1, 0, 0);
        c.lineWidth = 1;
        c.stroke(device);
        c.restore();
      };
      const outside = (path) => {
        // A difference clip: everything but [path] (whose own fill rule it does not keep).
        const p = new Path2D();
        p.rect(-HUGE, -HUGE, 2 * HUGE, 2 * HUGE);
        p.addPath(path);
        current.clip(p, 'evenodd');
      };
      const fillScreen = (color) => {
        current.save();
        current.setTransform(1, 0, 0, 1, 0, 0);
        current.fillStyle = argb(color);
        current.fillRect(0, 0, width, height);
        current.restore();
      };

      frame.ops.forEach((op, index) => {
        switch (op[0]) {
          case 'save':
            stack.push({ matrix });
            current.save();
            break;
          case 'saveLayer': {
            // Drawn into a canvas of its own, then composited with its alpha at restore.
            const layer = new OffscreenCanvas(width, height);
            const layerCtx = layer.getContext('2d');
            layerCtx.setTransform(matrix);
            stack.push({ matrix, layer, parent: current, alpha: op[2] / 255 });
            current.save();
            current = layerCtx;
            break;
          }
          case 'restore': {
            const level = stack.pop();
            if (!level) break;
            if (level.layer) {
              current = level.parent;
              current.save();
              current.setTransform(1, 0, 0, 1, 0, 0);
              current.globalAlpha = level.alpha;
              current.drawImage(level.layer, 0, 0);
              current.restore();
            }
            current.restore();
            matrix = level.matrix;
            current.setTransform(matrix);
            break;
          }
          case 'matrix':
            matrix = base.multiply(new DOMMatrix(op.slice(1, 7)));
            current.setTransform(matrix);
            break;
          case 'clipRect': {
            const p = new Path2D();
            p.rect(op[1], op[2], op[3] - op[1], op[4] - op[2]);
            if (op[5] === 'intersect') current.clip(p);
            else if (op[5] === 'difference') outside(p);
            break;
          }
          case 'clipPath': {
            const p = new Path2D(op[1].d);
            const rule = op[1].fill === 'evenOdd' ? 'evenodd' : 'nonzero';
            if (op[2] === 'intersect') current.clip(p, rule);
            else if (op[2] === 'difference') outside(p);
            break;
          }
          case 'color':
            if (op[2] === 'clear' || op[2] === 'src') {
              current.save();
              current.setTransform(1, 0, 0, 1, 0, 0);
              current.clearRect(0, 0, width, height);
              current.restore();
              if (op[2] === 'src') fillScreen(op[1]);
            } else {
              fillScreen(op[1]);
            }
            break;
          case 'paint':
            if (op[1].shader) {
              // The whole clip through the gradient, in the space it was recorded in.
              // drawPaint fills whatever the paint's style.
              apply({ ...op[1], s: 'fill' }, (c) => c.fillRect(-HUGE, -HUGE, 2 * HUGE, 2 * HUGE), () => {});
            } else {
              fillScreen(op[1].c ?? 0xff000000);
            }
            break;
          case 'rect': {
            const p = new Path2D();
            p.rect(op[1], op[2], op[3] - op[1], op[4] - op[2]);
            shape(p, op[5]);
            break;
          }
          case 'rrect': {
            const [l, t, r, b] = sorted(op[1], op[2], op[3], op[4]);
            const p = new Path2D();
            p.roundRect(l, t, r - l, b - t, [{ x: Math.max(0, op[5]), y: Math.max(0, op[6]) }]);
            shape(p, op[7]);
            break;
          }
          case 'oval': {
            const [l, t, r, b] = sorted(op[1], op[2], op[3], op[4]);
            const p = new Path2D();
            p.ellipse((l + r) / 2, (t + b) / 2, (r - l) / 2, (b - t) / 2, 0, 0, 2 * Math.PI);
            shape(p, op[5]);
            break;
          }
          case 'arc': {
            const [start, sweep, useCenter, paint] = op.slice(5);
            const [l, t, r, b] = sorted(op[1], op[2], op[3], op[4]);
            const cx = (l + r) / 2;
            const cy = (t + b) / 2;
            const p = new Path2D();
            const full = Math.abs(sweep) >= 360;
            // A full sweep is the whole oval, without radii to its center.
            const wedge = useCenter && !full;
            if (wedge) p.moveTo(cx, cy);
            const from = (start * Math.PI) / 180;
            const to = full ? from + 2 * Math.PI * Math.sign(sweep || 1) : ((start + sweep) * Math.PI) / 180;
            p.ellipse(cx, cy, (r - l) / 2, (b - t) / 2, 0, from, to, sweep < 0);
            if (wedge) p.closePath();
            shape(p, paint);
            break;
          }
          case 'line': {
            const p = new Path2D();
            p.moveTo(op[1], op[2]);
            p.lineTo(op[3], op[4]);
            // A line is only ever stroked, whatever its paint's style.
            shape(p, Object.assign({}, op[5], { s: 'stroke' }));
            break;
          }
          case 'path':
            shape(new Path2D(op[1].d), op[2], op[1].fill === 'evenOdd' ? 'evenodd' : 'nonzero');
            break;
          case 'text': {
            const [, plain, x, y, paint, run] = op;
            // A run is laid out in its direction in the order given: overridden, so the browser's
            // bidi does not reorder it. Plain text is laid out bidirectionally, in the direction of
            // its first strong character, as Android's drawText lays it out.
            const rtl = run ? run === 'rtl' : firstStrongRtl(plain);
            const string = run ? (rtl ? '\u202e' : '\u202d') + plain + '\u202c' : plain;
            apply(
              paint,
              (c) => text(c, string, x, y, paint, rtl, scale, 'fill'),
              (c) => text(c, string, x, y, paint, rtl, scale, 'stroke'),
            );
            // Decorations once, over both.
            text(current, string, x, y, paint, rtl, scale, 'decorations');
            break;
          }
          case 'image': {
            const bitmap = this.images.get(String(op[1]));
            if (!bitmap) break;
            const src = op[2] || [0, 0, bitmap.width, bitmap.height];
            const dst = op[3];
            const paint = op[4] || {};
            current.save();
            current.imageSmoothingEnabled = !!paint.filter;
            current.globalAlpha = paint.c === undefined ? 1 : ((paint.c >>> 24) & 255) / 255;
            current.drawImage(bitmap, src[0], src[1], src[2] - src[0], src[3] - src[1], dst[0], dst[1], dst[2] - dst[0], dst[3] - dst[1]);
            current.restore();
            break;
          }
          case 'raster': {
            const bitmap = this.images.get(String(op[5]));
            if (!bitmap) break;
            current.save();
            current.setTransform(base);
            current.imageSmoothingEnabled = scale !== 1;
            // An erase raster is a mask: its alpha clears what is beneath it.
            if (op[6] === 'erase') current.globalCompositeOperation = 'destination-out';
            current.drawImage(bitmap, op[1], op[2]);
            current.restore();
            break;
          }
          default:
            // An operation of a later format: skipped.
            break;
        }
      });
      while (current !== ctx && stack.length) {
        const level = stack.pop();
        if (level.layer) current = level.parent;
      }
      ctx.restore();
    }
  }

  /** Whether [string]'s first strongly directional character is right-to-left. */
  function firstStrongRtl(string) {
    for (const ch of string) {
      if (/[\u0590-\u08ff\ufb1d-\ufdff\ufe70-\ufefc]|[\u{10800}-\u{10fff}]|[\u{1e800}-\u{1efff}]/u.test(ch)) return true;
      if (/\p{L}/u.test(ch)) return false;
    }
    return false;
  }

  /**
   * Android's text, on its baseline at (x, y), with the browser's fonts: [part] is its `fill`, its
   * `stroke` (with the stroke [ctx] is set up with) or its `decorations` (fake bold, underline,
   * strike-through).
   */
  function text(ctx, string, x, y, paint, rtl, scale, part) {
    const size = paint.size ?? 12;
    // Text of size 0 draws nothing, as on Android (a canvas would take its default size).
    if (!(size > 0)) return;
    ctx.save();
    // An app's own font is its file, the style already in it; a system face is the browser's.
    const family = paint.google ? `${googleFamily(paint.google)}, sans-serif`
      : paint.font ? `${fontFamily(paint.font)}, sans-serif` : paint.family || 'sans-serif';
    const italic = paint.italic && !paint.font ? 'italic ' : '';
    ctx.font = `${italic}${paint.weight || 400} ${size}px ${family}`;
    ctx.textAlign = paint.align || 'left';
    ctx.textBaseline = 'alphabetic';
    ctx.direction = rtl ? 'rtl' : 'ltr';
    if (paint.letterSpacing && 'letterSpacing' in ctx) ctx.letterSpacing = `${paint.letterSpacing * size}px`;
    ctx.translate(x, y);
    if (paint.scaleX !== undefined || paint.skewX !== undefined) {
      ctx.transform(paint.scaleX ?? 1, 0, paint.skewX ?? 0, 1, 0, 0);
    }
    if (part === 'fill') ctx.fillText(string, 0, 0);
    if (part === 'stroke') ctx.strokeText(string, 0, 0);
    if (part === 'decorations') {
      const color = argb(paint.c ?? 0xff000000);
      ctx.fillStyle = color;
      if (paint.fakeBold) {
        ctx.strokeStyle = color;
        ctx.lineWidth = size / 24;
        ctx.strokeText(string, 0, 0);
      }
      if (paint.underline || paint.strike) {
        const width = ctx.measureText(string).width;
        const left = ctx.textAlign === 'center' ? -width / 2 : ctx.textAlign === 'right' ? -width : 0;
        const thickness = Math.max(size / 18, 1 / scale);
        if (paint.underline) ctx.fillRect(left, size * 0.11, width, thickness);
        if (paint.strike) ctx.fillRect(left, -size * 0.28, width, thickness);
      }
    }
    ctx.restore();
  }

  root.DisplayListRenderer = DisplayListRenderer;
  if (typeof module !== 'undefined') module.exports = { DisplayListRenderer };
})(typeof window !== 'undefined' ? window : globalThis);
