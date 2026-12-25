// The moving screen as H.264, on every page that shows one: a decoder for each screen, which hands
// back pictures the page draws as it does an image.
(() => {
  'use strict';

  const MAX_FAILURES = 3;
  let failures = 0;
  let on = false;

  // Only a secure page has a decoder. `?video=off` in its address asks for images.
  const ready = (async () => {
    if (typeof VideoDecoder !== 'function' || new URLSearchParams(location.search).get('video') === 'off') return;
    try { on = !!(await VideoDecoder.isConfigSupported({ codec: 'avc1.640028', optimizeForLatency: true })).supported; } catch (_) {}
  })();

  /** The `avc1.…` name of a stream, from the profile and level its parameter set starts with. */
  function codecOf(unit) {
    for (let i = 0; i + 6 < unit.length; i++) {
      if (unit[i] === 0 && unit[i + 1] === 0 && unit[i + 2] === 1 && (unit[i + 3] & 31) === 7) {
        return 'avc1.' + [unit[i + 4], unit[i + 5], unit[i + 6]].map((b) => b.toString(16).padStart(2, '0')).join('');
      }
    }
    return null;
  }

  /**
   * One screen's video. `draw(picture, m)` shows the picture of the message whose header is `m`,
   * `ack(seq)` tells the server that a message is done with, drawn or not, `askForKey()` asks it for
   * a unit a decoder can start from, and `failed(error)` says that decoding keeps failing: `codecs`
   * has no video from then on.
   */
  function screen({ draw, ack, askForKey, failed }) {
    let decoder = null, codec = null, asked = false;
    // A unit's `seq` goes through the decoder as its timestamp.
    const waiting = new Map();

    function close() {
      const old = decoder;
      decoder = null;
      waiting.forEach((m) => ack(m.seq));
      waiting.clear();
      if (old && old.state !== 'closed') { try { old.close(); } catch (_) {} }
    }

    function ask() {
      if (asked) return;
      asked = true;
      askForKey();
    }

    function fail(which, e) {
      if (decoder !== which) return;
      close();
      if (++failures < MAX_FAILURES) { ask(); return; }
      if (!on) return;
      on = false;
      failed(e);
    }

    function open(name) {
      codec = name;
      asked = false;
      const mine = new VideoDecoder({
        output: (picture) => {
          const m = waiting.get(picture.timestamp);
          waiting.delete(picture.timestamp);
          failures = 0;
          if (m && decoder === mine) draw(picture, m);
          picture.close();
          if (m) ack(m.seq);
        },
        error: (e) => fail(mine, e),
      });
      decoder = mine;
      try { mine.configure({ codec, optimizeForLatency: true }); } catch (e) { fail(mine, e); }
    }

    function unit(m, bytes) {
      if (m.key) {
        const name = codecOf(bytes);
        if (decoder && name !== codec) close();
        if (!decoder && name) open(name);
      }
      if (!decoder) {
        ack(m.seq);
        if (on) ask();
        return;
      }
      waiting.set(m.seq, m);
      const mine = decoder;
      try {
        mine.decode(new EncodedVideoChunk({ type: m.key ? 'key' : 'delta', timestamp: m.seq, data: bytes }));
      } catch (e) { fail(mine, e); }
    }

    return { unit, close };
  }

  window.SimVideo = {
    ready,
    /** What a page's `hello` lists, once `ready`. */
    codecs: () => (on ? ['h264'] : []).concat(['jpeg', 'png']),
    screen,
  };
})();
