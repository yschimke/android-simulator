// The page a view-only link opens (`/watch#<session>.<token>`): the session's screens as they change,
// and where they are touched. It has no way to send input, and the server's socket takes none.
(() => {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const KEY = 'sim-watch', RETRY_MILLIS = 2000, RETRIES = 5;
  const NAMES = { phone: 'Phone', watch: 'Watch', tv: 'TV', car: 'Car', glimmer: 'Glasses', xr: 'Headset', quest: 'Quest' };
  const screens = new Map();
  const utf8 = new TextDecoder();
  let ws = null, over = false, tries = 0, stage = null;

  // Signing in leaves the page and comes back without the fragment: this tab keeps it meanwhile.
  function linkKey() {
    const here = location.hash.slice(1);
    try {
      if (here) { sessionStorage.setItem(KEY, here); return here; }
      return sessionStorage.getItem(KEY) || '';
    } catch (_) { return here; }
  }
  const key = linkKey(), dot = key.indexOf('.');

  function say(text) { $('watch-message').hidden = !text; $('watch-message').textContent = text || ''; }
  function send(m) { if (ws && ws.readyState === 1) ws.send(JSON.stringify(m)); }
  function sayHello() { send({ type: 'hello', codecs: SimVideo.codecs() }); }
  function dropScreens() { screens.forEach((s) => s.video.close()); screens.clear(); }
  function finish(text) {
    over = true; $('watch-live').hidden = true; say(text);
    $('watch-devices').textContent = ''; dropScreens();
  }

  function connect() {
    const scheme = location.protocol === 'https:' ? 'wss:' : 'ws:';
    ws = new WebSocket(scheme + '//' + location.host + '/api/simulator/v1/sessions/' + encodeURIComponent(key.slice(0, dot))
      + '/watch/ws?token=' + encodeURIComponent(key.slice(dot + 1)));
    ws.binaryType = 'arraybuffer';
    ws.onopen = () => {
      SimVideo.ready.then(sayHello);
      if (document.hidden) send({ type: 'visibility', visible: false });
    };
    ws.onmessage = (e) => {
      if (e.data instanceof ArrayBuffer) { onFrame(e.data); return; }
      let m; try { m = JSON.parse(e.data); } catch (_) { return; }
      onMessage(m);
    };
    ws.onclose = () => {
      if (over) return;
      $('watch-live').hidden = true;
      if (++tries > RETRIES) { finish('The connection to the session was lost. Reload the page to try again.'); return; }
      say('Reconnecting…'); setTimeout(connect, RETRY_MILLIS);
    };
  }

  function onMessage(m) {
    if (m.type === 'stage') {
      tries = 0; stage = m.stage; $('watch-live').hidden = stage !== 'live';
      const asleep = stage === 'paused' || stage === 'hibernated';
      $('watch-devices').classList.toggle('asleep', asleep);
      $('watch-devices').dataset.label = 'Paused until its owner uses it';
      say(stage === 'live' || asleep ? '' : m.label + '…');
    } else if (m.type === 'lane') lane(m);
    else if (m.type === 'event') {
      const e = m.event || {}, s = screens.get(screenKey(m.device, e.display)) || screens.get(m.device);
      if (e.event === 'input' && s && s.w && s.h) SimMarks.show(s.screen, s.w, s.h, e, e.by === 'agent' ? e.name || 'Agent' : null);
    } else if (m.type === 'ended') ended(m);
  }

  function ended(m) {
    if (m.code === 'simulator_share_stopped') finish('The person sharing this session stopped sharing it.');
    else if (m.code === 'simulator_session_unknown') finish('This link no longer works: the session ended, or its owner stopped sharing it.');
    else if (m.code === 'simulator_watch_full') finish('This session has as many people watching as it takes. Try again later.');
    else if (m.code === 'simulator_sign_in_required') {
      finish('Your sign-in has expired. Reload the page to sign in again.');
    } else finish('The session has ended.');
  }

  function screenKey(device, display) { return display == null ? device : device + '@' + display; }

  function lane(m) {
    $('watch-title').textContent = m.title; document.title = m.title + ' (view only)';
    const root = $('watch-devices'); root.textContent = ''; dropScreens();
    for (const d of m.devices) {
      add(d.device, null, d, NAMES[d.device] || d.device);
      for (const o of d.displays || []) add(d.device, o.id, o, o.name);
    }
  }
  function add(device, display, d, name) {
    const wrap = document.createElement('div');
    wrap.className = 'device live ' + (display == null ? device : 'glasses');
    const screen = document.createElement('div');
    screen.className = 'screen' + (device === 'watch' && display == null && d.round === false ? ' square' : '');
    const canvas = document.createElement('canvas');
    canvas.setAttribute('role', 'img'); canvas.setAttribute('aria-label', name + ' screen');
    const wait = document.createElement('div'); wait.className = 'wait'; wait.textContent = 'Waiting for a picture';
    const label = document.createElement('div'); label.className = 'name'; label.textContent = name;
    screen.append(canvas, wait); wrap.append(screen, label); $('watch-devices').appendChild(wrap);
    const s = { device, side: display != null, screen, canvas, ctx: canvas.getContext('2d'), wait, w: d.widthPx, h: d.heightPx, drawn: -1 };
    s.video = SimVideo.screen({
      draw: (picture, m) => draw(s, picture, m), ack,
      askForKey: () => send({ type: 'requestFrame', video: screenKey(device, display) }),
      failed: sayHello,
    });
    screens.set(screenKey(device, display), s); size(s);
  }
  function size(s) {
    if (!s.w || !s.h) return;
    const small = s.device === 'watch' || s.side;
    const maxH = Math.max(160, Math.min(window.innerHeight - 170, small ? 360 : 820));
    const maxW = Math.min($('watch-devices').clientWidth - 28, small ? 360 : Infinity);
    const scale = Math.min(maxH / s.h, maxW / s.w, 1);
    s.screen.style.width = Math.round(s.w * scale) + 'px'; s.screen.style.height = Math.round(s.h * scale) + 'px';
  }
  window.addEventListener('resize', () => screens.forEach(size));

  function ack(seq) { send({ type: 'frameAck', seq }); }
  function draw(s, picture, m) {
    if (m.seq < s.drawn) return;
    s.drawn = m.seq;
    // A video picture's own size may be a pixel over the screen's; an image's is the screen's.
    const w = picture.width || m.widthPx, h = picture.height || m.heightPx;
    if (s.canvas.width !== w || s.canvas.height !== h) { s.canvas.width = w; s.canvas.height = h; }
    s.ctx.globalCompositeOperation = 'copy'; s.ctx.drawImage(picture, 0, 0);
    if (s.w !== (m.widthPx || w) || s.h !== (m.heightPx || h)) { s.w = m.widthPx || w; s.h = m.heightPx || h; size(s); }
    s.wait.hidden = true;
  }

  // As the viewer's binary frames: a length, a JSON header of that length, then the picture.
  function onFrame(buf) {
    let m, length;
    try {
      length = new DataView(buf).getUint16(0);
      m = JSON.parse(utf8.decode(new Uint8Array(buf, 2, length)));
    } catch (_) { return; }
    const s = screens.get(screenKey(m.device, m.display));
    if (!s) { ack(m.seq); return; }
    if (m.codec === 'h264') { s.video.unit(m, new Uint8Array(buf, 2 + length)); return; }
    createImageBitmap(new Blob([new Uint8Array(buf, 2 + length)], { type: 'image/' + m.codec })).then((bmp) => {
      draw(s, bmp, m); bmp.close(); ack(m.seq);
    }, () => ack(m.seq));
  }

  document.addEventListener('visibilitychange', () => send({ type: 'visibility', visible: !document.hidden }));
  // Another link opened in this tab changes the fragment alone.
  window.addEventListener('hashchange', () => location.reload());

  if (dot < 1) finish('This page needs the whole link that was shared with you.');
  else if (!$('watch-signin')) connect();
})();
