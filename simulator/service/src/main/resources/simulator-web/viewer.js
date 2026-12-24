// The viewer, for the service's own page and an embed alike. Vanilla, and served from this origin
// (`/simulator-web/viewer.js`): the embed's CSP allows this origin's script only. Its config is the
// page's `#sim-config` JSON.
(() => {
  const cfg = JSON.parse(document.getElementById('sim-config').textContent);
  const $ = (id) => document.getElementById(id);
  const params = new URLSearchParams(location.search);
  // ?token= is the admin token on this server's page and an embed token in an embed. Either way it
  // leaves the address bar at once, so it is not in history, a bookmark or a screenshot.
  const token = params.get('token');
  if (params.has('token')) {
    params.delete('token');
    history.replaceState(null, '', location.pathname + (params.toString() ? '?' + params : ''));
  }
  const adminToken = cfg.embed ? null : token;
  const embedToken = cfg.embed ? token : null;
  const parentOrigin = (() => {
    if (!cfg.embed || window.parent === window) return null;
    let o = null;
    try { o = (location.ancestorOrigins && location.ancestorOrigins[0]) || null; } catch (_) {}
    if (!o && document.referrer) { try { o = new URL(document.referrer).origin; } catch (_) {} }
    return o && cfg.parents.includes(o) ? o : null;
  })();
  const toParent = (type, body) => {
    if (parentOrigin) window.parent.postMessage(Object.assign({ source: 'compose-preview-simulator', type }, body || {}), parentOrigin);
  };

  let ws = null, session = null, nextId = 1, lane = null, asleep = false;
  let audioEnabled = false, audioCtx = null, audioDecayTimer = 0, audioTick = 0;
  const audioSources = new Set();
  const audioNextTimes = new Map();
  const audioLevels = new Map();
  const pending = new Map();
  const screens = new Map();

  function stopAudioNodes() {
    audioSources.forEach((src) => { try { src.stop(); } catch (_) {} });
    audioSources.clear();
    audioNextTimes.clear();
  }

  function updateAudioUi() {
    const btn = $('sim-audio');
    if (!btn) return;
    const now = Date.now();
    let maxLevel = 0, playing = false;
    audioLevels.forEach((v, k) => {
      if (now - v.at > 700) { audioLevels.delete(k); return; }
      if (v.playing) playing = true;
      if (v.level > maxLevel) maxLevel = v.level;
    });
    const sounding = playing && maxLevel > 0.015;
    btn.classList.toggle('on', audioEnabled);
    btn.classList.toggle('sounding', sounding);
    btn.setAttribute('aria-pressed', audioEnabled ? 'true' : 'false');
    const label = audioEnabled
      ? 'Mute sound'
      : (sounding ? 'Unmute sound (audio playing)' : 'Unmute sound');
    btn.setAttribute('aria-label', label);
    btn.title = audioEnabled
      ? 'Sound on — click to mute'
      : (sounding ? 'Audio playing (muted) — click to unmute' : 'Sound muted — click to unmute');
    const bars = btn.querySelectorAll('.eq i');
    if (bars.length === 3) {
      if (!sounding) {
        bars[0].style.height = '2px'; bars[1].style.height = '2px'; bars[2].style.height = '2px';
      } else {
        audioTick++;
        const weights = [
          0.62 + 0.35 * Math.sin(audioTick * 1.1),
          0.95 + 0.15 * Math.cos(audioTick * 0.9),
          0.55 + 0.4 * Math.sin(audioTick * 1.5 + 1.4),
        ];
        for (let i = 0; i < 3; i++) {
          const h = Math.max(3, Math.min(12, Math.round(2 + maxLevel * 10 * weights[i])));
          bars[i].style.height = h + 'px';
        }
      }
    }
  }

  function toggleAudio() {
    audioEnabled = !audioEnabled;
    if (audioEnabled) {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (AC && !audioCtx) {
        try { audioCtx = new AC(); } catch (_) { audioCtx = null; }
      }
      if (audioCtx && audioCtx.state === 'suspended') {
        audioCtx.resume().catch(() => {});
      }
      audioNextTimes.clear();
      send({ type: 'audio', enabled: true });
    } else {
      stopAudioNodes();
      send({ type: 'audio', enabled: false });
    }
    updateAudioUi();
  }

  function schedulePcm16(device, pcmView, sampleRate, channels) {
    if (!audioEnabled || !audioCtx || !pcmView || pcmView.byteLength < 2) return;
    const ch = Math.max(1, Math.min(2, channels || 2));
    const rate = Math.max(8000, Math.min(192000, sampleRate || 44100));
    const frames = Math.floor(pcmView.byteLength / (ch * 2));
    if (frames <= 0) return;
    if (audioCtx.state === 'suspended') audioCtx.resume().catch(() => {});
    const buf = audioCtx.createBuffer(ch, frames, rate);
    for (let c = 0; c < ch; c++) {
      const dst = buf.getChannelData(c);
      for (let f = 0; f < frames; f++) {
        dst[f] = pcmView.getInt16((f * ch + c) * 2, true) / 32768;
      }
    }
    const now = audioCtx.currentTime;
    const key = device || 'phone';
    let next = audioNextTimes.get(key) || 0;
    if (next < now + 0.015) next = now + 0.08;
    if (next > now + 0.45) return;
    const src = audioCtx.createBufferSource();
    src.buffer = buf;
    src.connect(audioCtx.destination);
    src.onended = () => audioSources.delete(src);
    audioSources.add(src);
    src.start(next);
    audioNextTimes.set(key, next + buf.duration);
  }

  function onAudioPacket(m, pcmView) {
    const dev = m.device || 'phone';
    audioLevels.set(dev, {
      playing: !!m.playing,
      level: typeof m.level === 'number' ? m.level : 0,
      at: Date.now(),
    });
    clearTimeout(audioDecayTimer);
    audioDecayTimer = setTimeout(updateAudioUi, 750);
    updateAudioUi();
    if (audioEnabled && pcmView && pcmView.byteLength >= 2) {
      schedulePcm16(dev, pcmView, m.sampleRate, m.channels);
    }
  }

  function base64ToDataView(b64) {
    try {
      const bin = atob(b64);
      const bytes = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
      return new DataView(bytes.buffer);
    } catch (_) { return null; }
  }

  const headers = () => {
    const h = { 'Content-Type': 'application/json' };
    if (adminToken) h[cfg.adminHeader] = adminToken;
    return h;
  };
  const say = (text) => { const m = $('sim-message'); m.textContent = text || ''; m.hidden = !text; };
  const log = (text) => {
    const li = document.createElement('li'); li.textContent = text;
    const ol = $('sim-log'); ol.appendChild(li); while (ol.children.length > 80) ol.firstChild.remove();
  };

  function setModes(modes) {
    const sel = $('sim-mode'); sel.innerHTML = '';
    const names = {
      phone: 'Phone', watch: 'Watch', paired: 'Phone + watch (paired)',
      tv: 'TV', glimmer: 'Glasses', xr: 'XR', quest: 'Quest', car: 'Car',
    };
    modes.forEach((m) => { const o = document.createElement('option'); o.value = m; o.textContent = names[m] || m; sel.appendChild(o); });
    const wanted = params.get('mode'); if (wanted && modes.includes(wanted)) sel.value = wanted;
    // The devices are on the page instead ([initPlan]); the menu stays for the embed's `mode`.
    $('sim-mode-wrap').hidden = true;
    if (!plan.size) initPlan(modes, wanted);
  }

  // --- The start screen ---------------------------------------------------------------------------
  // Each device is on the page before it runs: its frame at the size it will start with, the app's
  // startup screen under a scrim, and its own Start. A paired app's session always holds both
  // devices, the ones not started yet waiting off screen, so a watch added later pairs with the
  // phone already running.
  const PROFILES = cfg.profiles || [];
  // A touch screen, which is offered this screen's own display; and full screen's state (below).
  const coarse = !!(window.matchMedia && matchMedia('(pointer: coarse)').matches);
  let fsOn = false, wakeLock = null, navTimer = 0;
  const SDKS = cfg.sdks || [];
  // Keep visitors on the default API level (SDKS[0], API 37 — the pooled/AOT fast path).
  // Non-default API levels stay reachable via ?sdk=<level> (or ?sdk=all) in the URL or the API.
  const sdkParam = params.get('sdk');
  const showSdkPicker = params.has('sdk');
  const requestedSdk = sdkParam ? Number(sdkParam) : NaN;
  const defaultSdk = SDKS.includes(requestedSdk) ? requestedSdk : SDKS[0];
  const DEVICES = ['phone', 'watch', 'tv', 'glimmer', 'xr', 'quest', 'car'];
  const PAIRED_DEVICES = ['phone', 'watch'];
  const NAMES = { phone: 'Phone', watch: 'Watch', tv: 'TV', glimmer: 'Glasses', xr: 'XR', quest: 'Quest', car: 'Car' };
  const ADD_NAMES = { phone: 'phone', watch: 'watch', tv: 'TV', glimmer: 'glasses', xr: 'XR', quest: 'Quest', car: 'car' };
  const ANDROID = { 33: '13', 34: '14', 35: '15', 36: '16', 37: '17' };
  let available = [], pairable = false, stageInfo = null, sessionDevices = null;
  // device -> { shown, profile, sdk, state: idle | queued | starting | running, initial, since, error }
  const plan = new Map();
  const cards = new Map();
  const profilesOf = (device) => PROFILES.filter((p) => p.device === device);
  const profileOf = (id) => PROFILES.find((p) => p.id === id);
  const sdkLabel = (l) => (ANDROID[l] ? 'Android ' + ANDROID[l] + ' (API ' + l + ')' : 'API ' + l);

  // The app's startup screens, by name (a device's for its default display, else a display's
  // profile), each when it was taken; null until the app's summary says, when only the default's
  // is asked for, as before there was one per display.
  let startupShots = null;

  function initPlan(modes, wanted) {
    available = DEVICES.filter((d) => modes.includes(d) || (PAIRED_DEVICES.includes(d) && modes.includes('paired')));
    pairable = modes.includes('paired');
    const shown =
      wanted === 'paired' && pairable ? PAIRED_DEVICES.slice()
        : wanted && available.includes(wanted) ? [wanted]
        : available.slice(0, 1);
    for (const d of available) {
      const p = plan.get(d) || { profile: (profilesOf(d)[0] || {}).id, sdk: defaultSdk, state: 'idle', error: null };
      p.shown = shown.includes(d);
      plan.set(d, p);
    }
    if (available.includes('phone') && coarse) fitProfile();
    $('sim-full').hidden = !!cfg.embed || !available.includes('phone');
    renderPlan();
  }

  function el(tag, cls, text) { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; }

  function progressText(device, p) {
    if (p.state === 'starting' || (p.state === 'queued' && !p.initial && session)) {
      return p.state === 'queued' ? 'Waiting for the session to go live' : 'Booting the ' + device + ', paired with the running devices';
    }
    return stageInfo ? stageInfo.label : 'Asking for a simulator';
  }

  function pendingCard(device, p) {
    const prof = profileOf(p.profile) || { w: device === 'watch' ? 227 : 411, h: device === 'watch' ? 227 : 891, round: device === 'watch' };
    const wrap = el('div', 'device pending ' + device);
    const screen = el('div', 'screen' + (device === 'watch' && !prof.round ? ' square' : ''));
    const scale = device === 'watch' ? Math.min(1.1, 240 / prof.w) : Math.min(440 / prof.h, 520 / prof.w);
    screen.style.width = Math.round(prof.w * scale) + 'px';
    screen.style.height = Math.round(prof.h * scale) + 'px';
    screen.appendChild(el('div', 'splash', ((document.title || cfg.appId).trim().charAt(0) || '?').toUpperCase()));
    // The app's startup screen on the display it is about to start, never another display's
    // stretched to fit: there is none for a build, or before a first run on that display. The
    // default display's is the device's own name (as the index shows it); another preset's is its
    // profile's; one sized to this screen has the default's.
    const preset = p.profile && !/^fit-/.test(p.profile) && p.profile !== (profilesOf(device)[0] || {}).id;
    const shotName = preset ? p.profile : device;
    const taken = startupShots ? startupShots[shotName] : preset ? undefined : 0;
    if (cfg.appId.indexOf(':') < 0 && taken !== undefined) {
      const img = new Image(); img.alt = ''; img.className = 'shot';
      img.onerror = () => img.remove();
      img.src = '/simulator/' + encodeURIComponent(cfg.appId) + '/startup/' + encodeURIComponent(shotName) + '.png' + (taken ? '?t=' + taken : '');
      screen.appendChild(img);
    }
    const scrim = el('div', 'scrim');
    const refs = { wrap };
    if (p.state === 'idle') {
      scrim.appendChild(el('div', 'status', p.error ? 'Could not start: ' + p.error : 'Not running'));
      const go = el('button', 'go', session ? 'Start ' + device : 'Start');
      go.type = 'button'; go.title = 'Start the ' + device;
      go.onclick = () => startDevices([device]);
      scrim.appendChild(go);
    } else {
      refs.status = el('div', 'status', progressText(device, p));
      refs.bar = el('progress');
      refs.elapsed = el('div', 'elapsed');
      scrim.append(refs.status, refs.bar, refs.elapsed);
    }
    screen.appendChild(scrim);
    const opts = el('div', 'opts');
    const idle = p.state === 'idle';
    const profiles = profilesOf(device);
    if (profiles.length > 1) {
      const sel = el('select'); sel.setAttribute('aria-label', NAMES[device] + ' display'); sel.disabled = !idle;
      profiles.forEach((o) => { const opt = el('option', null, o.label); opt.value = o.id; sel.appendChild(opt); });
      sel.value = p.profile; sel.onchange = () => { p.profile = sel.value; renderPlan(); };
      opts.appendChild(sel);
    }
    if (SDKS.length > 1 && (showSdkPicker || (p.sdk && p.sdk !== SDKS[0]))) {
      const sel = el('select'); sel.setAttribute('aria-label', NAMES[device] + ' Android version'); sel.disabled = !idle;
      SDKS.forEach((l) => { const opt = el('option', null, sdkLabel(l)); opt.value = String(l); sel.appendChild(opt); });
      sel.value = String(p.sdk); sel.onchange = () => { p.sdk = Number(sel.value); };
      opts.appendChild(sel);
    }
    const others = available.filter((d) => d !== device && plan.get(d).shown);
    if (idle && (others.length || session)) {
      const x = el('button', 'dismiss', '×'); x.type = 'button';
      x.title = 'Remove the ' + device; x.setAttribute('aria-label', 'Remove the ' + device);
      x.onclick = () => { p.shown = false; p.error = null; renderPlan(); };
      wrap.appendChild(x);
    }
    wrap.append(screen, opts, el('div', 'name', NAMES[device] + (idle ? '' : ' · starting')));
    return refs;
  }

  // The devices not on the page that can still join: each is added, and started, from its menu.
  function renderAdd() {
    const root = $('sim-add'); root.innerHTML = '';
    for (const d of available) {
      const p = plan.get(d);
      if (p.shown || p.state === 'running') continue;
      if (sessionDevices && !sessionDevices.includes(d)) continue;
      const label = ADD_NAMES[d] || d;
      const sel = el('select', 'add'); sel.setAttribute('aria-label', 'Add a ' + label);
      const head = el('option', null, '+ Add ' + label + '…'); head.value = ''; sel.appendChild(head);
      profilesOf(d).forEach((o) => { const opt = el('option', null, o.label); opt.value = o.id; sel.appendChild(opt); });
      sel.onchange = () => { if (!sel.value) return; p.profile = sel.value; startDevices([d]); };
      root.appendChild(sel);
    }
    root.hidden = !root.children.length;
  }

  function renderPlan() {
    const root = $('sim-devices');
    for (const d of available) {
      const p = plan.get(d);
      const want = p.shown && p.state !== 'running';
      const key = [p.state, p.profile, p.sdk, p.error, !!session, available.filter((o) => plan.get(o).shown).join()].join('|');
      const card = cards.get(d);
      if (!want) { if (card) { card.wrap.remove(); cards.delete(d); } continue; }
      if (!card || card.key !== key) {
        if (card) card.wrap.remove();
        const refs = pendingCard(d, p); refs.key = key;
        root.appendChild(refs.wrap); cards.set(d, refs);
      }
      tickCard(d);
    }
    renderAdd();
    const idle = available.filter((d) => plan.get(d).shown && plan.get(d).state === 'idle');
    $('sim-start').hidden = !!session || idle.length < 2;
    $('sim-start').textContent = idle.length > 2 ? 'Start all' : 'Start both';
  }

  // How far the launch is, 0 to 1, between the server's stage messages (one a second): its last
  // progress, moved on at the rate its time left implies, but never past the next tenth of the way,
  // so a slow phase does not run ahead of the server. Null when it gave none (queued, or an older
  // server).
  function launchProgress() {
    const m = stageInfo;
    if (!m || typeof m.progress !== 'number') return null;
    const since = Date.now() - (m.receivedAt || Date.now());
    const rate = m.etaMillis > 0 ? (1 - m.progress) / m.etaMillis : 0;
    return Math.min(0.995, m.progress + Math.min(0.1, rate * since));
  }

  function tickCard(d) {
    const p = plan.get(d), c = cards.get(d);
    if (!c || !c.status) return;
    c.status.textContent = progressText(d, p);
    const boot = p.initial && stageInfo && p.state !== 'starting';
    const frac = boot ? launchProgress() : null;
    if (frac != null) { c.bar.max = 1000; c.bar.value = Math.max(c.shown || 0, Math.round(frac * 1000)); c.shown = c.bar.value; }
    else if (boot && stageInfo.stage !== 'queued') { c.bar.max = stageInfo.steps; c.bar.value = stageInfo.step; }
    else c.bar.removeAttribute('value');
    const secs = Math.round((Date.now() - (p.since || Date.now())) / 1000) + ' s';
    // Its time left, once it is worth saying: not while a phase runs over what it usually takes.
    const left = frac != null && stageInfo.etaMillis != null ? Math.round((stageInfo.etaMillis - (Date.now() - stageInfo.receivedAt)) / 1000) : 0;
    c.elapsed.textContent = left >= 1 ? secs + ' · about ' + left + ' s to go' : secs;
  }
  setInterval(() => available.forEach(tickCard), 250);

  // Start [list]: with no session, a session that starts them (and holds the app's other devices,
  // waiting); with one, each joins it once it is live.
  async function startDevices(list) {
    const pairedStart = pairable && list.every((d) => PAIRED_DEVICES.includes(d));
    if (!session) {
      for (const d of available) {
        if (!list.includes(d) && plan.get(d).state === 'idle' && (!pairedStart || !PAIRED_DEVICES.includes(d))) {
          plan.get(d).shown = false;
        }
      }
    }
    list.forEach((d) => { const p = plan.get(d); p.shown = true; p.error = null; p.state = 'queued'; p.initial = false; p.since = Date.now(); });
    renderPlan();
    if (!session) { await start(); return; }
    if (lane) flushQueued();
  }

  function startBody() {
    let now = available.filter((d) => plan.get(d).state === 'queued');
    if (!now.length) {
      now = available.filter((d) => plan.get(d).shown && plan.get(d).state === 'idle');
      now.forEach((d) => { const p = plan.get(d); p.state = 'queued'; p.initial = true; p.error = null; p.since = Date.now(); });
    }
    now.forEach((d) => { plan.get(d).initial = true; });
    const sessionSet = pairable && now.length && now.every((d) => PAIRED_DEVICES.includes(d)) ? PAIRED_DEVICES : now;
    const devices = sessionSet.map((d) => {
      const p = plan.get(d), entry = { device: d, start: now.includes(d) };
      if (p.profile && p.profile !== (profilesOf(d)[0] || {}).id) entry.profile = p.profile;
      if (p.sdk && p.sdk !== SDKS[0]) entry.sdk = p.sdk;
      return entry;
    });
    return devices.length ? devices : undefined;
  }

  async function flushQueued() {
    if (!session) return;
    for (const d of available) {
      const p = plan.get(d);
      if (p.state !== 'queued' || p.initial) continue;
      if (!sessionDevices || !sessionDevices.includes(d)) { p.state = 'idle'; p.error = 'this session cannot add a ' + d; continue; }
      p.state = 'starting';
      const body = {};
      if (p.profile) body.profile = p.profile;
      if (p.sdk && p.sdk !== SDKS[0]) body.sdk = p.sdk;
      fetch(session.statusPath + '/devices/' + d + '/start', {
        method: 'POST', credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json', 'X-Simulator-Session-Secret': session.secret },
        body: JSON.stringify(body),
      }).then(async (r) => {
        if (r.ok) return;
        const b = await r.json().catch(() => ({}));
        p.state = 'idle'; p.error = b.reason || ('the server answered ' + r.status); renderPlan();
      }).catch(() => { p.state = 'idle'; p.error = 'could not reach the server'; renderPlan(); });
    }
    renderPlan();
  }

  // A stage message: each device's own state, for a device asked for after the launch.
  function onDeviceStates(m) {
    m.receivedAt = Date.now();
    stageInfo = m;
    const states = m.deviceStates || {}, errors = m.deviceErrors || {};
    for (const d of available) {
      const p = plan.get(d), s = states[d];
      if (s === 'starting' && p.state !== 'running') p.state = 'starting';
      else if (s === 'waiting' && p.state === 'starting') { p.state = 'idle'; p.error = errors[d] || 'it did not start'; }
    }
    renderPlan();
  }

  // A lane: the devices on screen are running; the session's others wait to be added.
  function onLanePlan(m) {
    const live = m.devices.map((d) => d.device);
    sessionDevices = live.concat(m.pending || []);
    for (const d of available) {
      const p = plan.get(d);
      if (live.includes(d)) { p.state = 'running'; p.shown = true; p.initial = false; p.error = null; }
      else if (!sessionDevices.includes(d) && p.state === 'idle') { p.shown = false; }
    }
    flushQueued();
  }

  function resetPlan() {
    sessionDevices = null; stageInfo = null;
    for (const d of available) { const p = plan.get(d); p.state = 'idle'; p.initial = false; }
    renderPlan();
  }


  // The app's releases, newest first (the first is what runs when none is asked for), then its pull
  // request and branch builds the visitor may run, each of which opens its own page. On a build's page
  // (`cfg.appId` is `build:<id>`) that build is chosen, and a release opens the app's page.
  const thisBuild = cfg.appId.startsWith('build:') ? cfg.appId.slice(6) : null;
  // `PR #782 · Add a loud banner… · sduiDebug (f13f094)`: the PR's title, cut to fit a menu.
  function buildLabel(b) {
    const title = b.title ? (b.title.length > 48 ? b.title.slice(0, 47) + '…' : b.title) : '';
    return (b.pr ? 'PR #' + b.pr : b.branch ? b.branch : 'Build') + (title ? ' · ' + title : '') + (b.variant ? ' · ' + b.variant : '') + (b.sha ? ' (' + b.sha + ')' : '');
  }
  let versionMenu = { versions: [], builds: [], appId: null };
  function setVersions(versions, builds, appId) {
    versionMenu = { versions, builds: builds || [], appId: appId || null };
    const sel = $('sim-version'); const was = sel.value; sel.innerHTML = '';
    const option = (parent, value, text) => { const o = document.createElement('option'); o.value = value; o.textContent = text; parent.appendChild(o); };
    versions.forEach((v, i) => option(sel, v, i ? v : v + ' (latest)'));
    // An app of uploaded APKs has no releases: what it runs is its current upload.
    if (!versions.length && versionMenu.builds.length) option(sel, '', 'Current upload');
    // Pull request builds, then a branch's lasting builds, each under its own heading.
    for (const [label, of] of [['Pull requests', (b) => !b.branch], ['Branches', (b) => !!b.branch]]) {
      const builds = versionMenu.builds.filter(of);
      if (!builds.length) continue;
      const group = document.createElement('optgroup'); group.label = label;
      builds.forEach((b) => {
        option(group, 'build:' + b.buildId, buildLabel(b));
        // The whole title, and when it was published, where the menu's label cuts it short.
        const o = group.lastChild;
        o.title = [b.title, b.publishedAtEpochMillis ? 'published ' + new Date(b.publishedAtEpochMillis).toLocaleString() : ''].filter(Boolean).join(' · ');
      });
      sel.appendChild(group);
    }
    // This page's own build, where no menu lists it any more: a newer build replaced it.
    if (thisBuild && !versionMenu.builds.some((b) => b.buildId === thisBuild)) {
      option(sel, 'build:' + thisBuild, 'This build (replaced)');
    }
    const values = Array.from(sel.options).map((o) => o.value);
    const wanted = thisBuild ? 'build:' + thisBuild : (was || params.get('version'));
    if (wanted && values.includes(wanted)) sel.value = wanted;
    $('sim-version-wrap').hidden = values.length < 2;
  }
  $('sim-version').addEventListener('change', (e) => {
    const v = e.target.value;
    if (v.startsWith('build:')) {
      const b = versionMenu.builds.find((x) => 'build:' + x.buildId === v);
      if (b && b.buildId !== thisBuild) location.assign(b.path);
    } else if (thisBuild && versionMenu.appId) {
      location.assign('/simulator/' + encodeURIComponent(versionMenu.appId) + (v ? '?version=' + encodeURIComponent(v) : ''));
    }
  });
  // The version the start asks for: none on a build's page, which runs that build.
  function chosenVersion() {
    const v = $('sim-version').value;
    if (thisBuild || v.startsWith('build:')) return undefined;
    return v || params.get('version') || undefined;
  }

  // A build a newer one replaced is no longer listed: its app is the one of its repository that
  // runs its packages (a repository's phone and Wear apps are told apart so), as the server's
  // `buildsOf` assigns builds, or the repository's only app.
  function replacedBuildApp(apps) {
    const repo = (cfg.repository || '').toLowerCase();
    if (!repo) return null;
    const siblings = apps.filter((a) => (a.repository || '').toLowerCase() === repo);
    const built = new Set(cfg.packages || []);
    const claimed = siblings.filter((a) => Object.values(a.packages || {}).some((p) => built.has(p)));
    if (claimed.length === 1) return claimed[0];
    return claimed.length === 0 && siblings.length === 1 ? siblings[0] : null;
  }

  async function discover() {
    if (cfg.modes.length) {
      if (cfg.startupShots) startupShots = cfg.startupShots;
      setModes(cfg.modes); setVersions(cfg.versions || []);
      if (thisBuild && !cfg.embed) {
        // The app this build is of, if the visitor may run it: its releases and other builds.
        try {
          const r = await fetch(cfg.api + '/apps', { headers: headers(), credentials: 'same-origin' });
          const apps = r.ok ? await r.json() : [];
          const app = apps.find((a) => (a.builds || []).some((b) => b.buildId === thisBuild)) || replacedBuildApp(apps);
          if (app && !session) setVersions(app.versions || [], app.builds, app.appId);
        } catch (_) {}
      }
      return;
    }
    try {
      const r = await fetch(cfg.api + '/apps', { headers: headers(), credentials: 'same-origin' });
      const apps = r.ok ? await r.json() : [];
      const app = apps.find((a) => a.appId === cfg.appId);
      if (app) { startupShots = app.startupShots || {}; appDownloadable = !!app.downloadable; $('sim-title').textContent = app.label; document.title = app.label; setModes(app.modes); setVersions(app.versions || [], app.builds, app.appId); }
    } catch (_) {}
  }

  async function start() {
    // One launch at a time: Run, `?run=1` and an embed's start can race while the app is discovered.
    if (session || $('sim-start').disabled) return;
    say(''); $('sim-start').disabled = true;
    const devices = startBody();
    const mode = devices ? undefined : ($('sim-mode').value || params.get('mode') || undefined);
    renderPlan();
    const version = chosenVersion();
    let r;
    try {
      r = await fetch(cfg.startPath || (cfg.api + '/apps/' + encodeURIComponent(cfg.appId) + '/sessions'), {
        method: 'POST', headers: headers(), credentials: 'same-origin',
        body: JSON.stringify({ mode, version, embedToken, embed: cfg.embed, devices, start: params.get('start') || undefined, resume: resumeCode || undefined }),
      });
    } catch (e) { $('sim-start').disabled = false; resetPlan(); say('Could not reach the server.'); return; }
    const body = await r.json().catch(() => ({}));
    if (!r.ok) {
      $('sim-start').disabled = false;
      resetPlan();
      if (body.code === 'simulator_sign_in_required' && cfg.signIn) {
        // Signed out: say so with the way in, which comes back to this page.
        say('Sign in to run this app. ');
        const a = document.createElement('a');
        // A handoff from the desktop survives the sign-in: the server spends its code only on a start.
        let back = location.pathname + location.search;
        if (resumeCode) back += (location.search ? '&' : '?') + 'resume=' + encodeURIComponent(resumeCode);
        a.href = cfg.signIn + '?return=' + encodeURIComponent(back);
        a.textContent = cfg.signIn.startsWith('/auth/github/') ? 'Sign in with GitHub' : 'Sign in';
        $('sim-message').appendChild(a);
        toParent('error', { code: body.code, reason: body.reason });
        return;
      }
      say(body.reason || ('The simulator could not start (' + r.status + ').'));
      toParent('error', { code: body.code, reason: body.reason });
      return;
    }
    resumeCode = null;
    rememberLaunch(body);
    attachSession(body);
  }

  // Each launch has its own URL (?launch=<session id>), its secret kept in this browser only: a
  // reload, or coming back later, wakes the same session where it was instead of starting anew.
  // An embed's sessions are not kept.
  const LAUNCH_KEY = 'sim-launch:';
  function setLaunchParam(id) {
    if (id) params.set('launch', id); else params.delete('launch');
    history.replaceState(null, '', location.pathname + (params.toString() ? '?' + params : '') + location.hash);
  }
  function rememberLaunch(body) {
    if (cfg.embed) return;
    try { localStorage.setItem(LAUNCH_KEY + body.sessionId, JSON.stringify(body)); } catch (_) {}
    setLaunchParam(body.sessionId);
  }
  function forgetLaunch(id) {
    if (!id) return;
    try { localStorage.removeItem(LAUNCH_KEY + id); } catch (_) {}
    if (params.get('launch') === id) setLaunchParam(null);
  }
  async function resumeLaunch() {
    const id = params.get('launch');
    if (cfg.embed || !id) return false;
    let saved = null;
    try { saved = JSON.parse(localStorage.getItem(LAUNCH_KEY + id) || 'null'); } catch (_) {}
    if (!saved || saved.appId !== cfg.appId) { forgetLaunch(id); return false; }
    let r;
    try { r = await fetch(saved.statusPath, { headers: { 'X-Simulator-Session-Secret': saved.secret }, credentials: 'same-origin' }); }
    catch (_) { return false; }
    const st = r.ok ? await r.json().catch(() => ({})) : {};
    if (!r.ok || st.stage === 'closed' || st.stage === 'failed') {
      forgetLaunch(id); say('That session has ended; run the app again.'); return false;
    }
    attachSession(saved);
    return true;
  }

  function attachSession(body) {
    session = body;
    audioEnabled = false; audioLevels.clear(); stopAudioNodes(); updateAudioUi();
    $('sim-start').hidden = true; $('sim-audio').hidden = false; $('sim-stop').hidden = false; $('sim-tools').hidden = false; $('sim-mode-wrap').hidden = true; $('sim-version-wrap').hidden = true; $('sim-live').hidden = false; $('sim-desktop').hidden = !!cfg.embed; $('sim-agent').hidden = !!cfg.embed; liveStage(null);
    sessionDevices = (body.devices || []).concat(body.pending || []);
    renderPlan();
    connect();
  }

  const canBitmap = typeof createImageBitmap === 'function';
  const utf8 = typeof TextDecoder === 'function' ? new TextDecoder() : null;

  function connect() {
    const scheme = location.protocol === 'https:' ? 'wss:' : 'ws:';
    ws = new WebSocket(scheme + '//' + location.host + session.socketPath + '?secret=' + encodeURIComponent(session.secret));
    ws.binaryType = 'arraybuffer';
    ws.onopen = () => {
      picturesSent = wantPictures();
      send({ type: 'hello', binary: canBitmap && !!utf8, codecs: ['jpeg', 'png'], ack: true, audio: true, displays: true, pictures: picturesSent });
      if (audioEnabled) send({ type: 'audio', enabled: true });
    };
    ws.onmessage = (e) => {
      if (e.data instanceof ArrayBuffer) { onBinaryFrame(e.data); return; }
      let m; try { m = JSON.parse(e.data); } catch (_) { return; } onMessage(m);
    };
    ws.onclose = () => { if (session) ended({ stage: 'closed' }); };
  }

  function send(obj) { if (ws && ws.readyState === 1) ws.send(JSON.stringify(obj)); }

  function ackFrame(seq) { if (seq != null) send({ type: 'frameAck', seq }); }

  // What the screens drew, for a page that measures it (.github/benchmarks/viewer_frontends.js):
  // `painted` counts the frames drawn to a screen, `paintedAt` is the latest's performance.now().
  const frameStats = (window.simFrameStats = { painted: 0, paintedAt: 0 });
  function paintFrame(s, source, w, h, seq) {
    if (seq != null && seq < (s.drawnSeq || 0)) return;
    if (seq != null) s.drawnSeq = seq;
    if (s.canvas) {
      const cw = source.width || w, ch = source.height || h;
      if (cw && ch && (s.canvas.width !== cw || s.canvas.height !== ch)) {
        s.canvas.width = cw; s.canvas.height = ch;
      }
      s.ctx.globalCompositeOperation = 'copy';
      s.ctx.drawImage(source, 0, 0);
      frameStats.painted++; frameStats.paintedAt = performance.now();
    }
    const nw = w || source.width, nh = h || source.height;
    if (nw && nh && (s.w !== nw || s.h !== nh)) { s.w = nw; s.h = nh; size(s); }
    s.wait.hidden = true;
  }

  // Experimental (`?render=rc`): a device's own screen drawn by the Remote Compose player from
  // the service's documents of it, not shown as the frame's picture. A frame still says when the
  // screen changed; the screen comes as a stream of changesets (below). The
  // documents' images are URLs, which the player does not fetch yet (rc-players 4.5.2 reads every
  // bitmap as inline bytes): its paint context is taught to, keeping each image the page has seen.
  //
  // The choice is kept in a cookie (`sim-render`), so the next page draws the same way: a page's
  // `?render=` (`rc`, `cmp`, or `pictures`, the default) wins and is kept, and a page without one
  // takes the cookie's. An embed takes its address alone: it is in another site's page.
  const RENDER_COOKIE = 'sim-render';
  const RENDER_MODES = ['rc', 'cmp'];
  const renderMode = (() => {
    const asked = new URLSearchParams(location.search).get('render');
    if (cfg.embed) return asked;
    if (asked !== null) {
      const keep = RENDER_MODES.includes(asked) ? asked : null;
      document.cookie = RENDER_COOKIE + '=' + (keep || '') + '; path=/; SameSite=Lax; max-age='
        + (keep ? 60 * 60 * 24 * 365 : 0);
      return keep;
    }
    const kept = document.cookie.split('; ').find((c) => c.startsWith(RENDER_COOKIE + '='));
    const mode = kept && kept.slice(RENDER_COOKIE.length + 1);
    return RENDER_MODES.includes(mode) ? mode : null;
  })();
  const renderRc = renderMode === 'rc' || renderMode === 'cmp';
  const rcImages = new Map();
  function rcTeach(player) {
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
        if (rcImages.size > 512) rcImages.delete(rcImages.keys().next().value);
      }
      this.bitmapPromises.set(id, image.then((img) => { if (img) this.bitmapCache.set(id, img); }));
    };
    proto.rcUrlBitmaps = true;
    return true;
  }
  // The screen as an RC stream (`displayList.rcstream`, rc-players' RC_STREAM.md): the service
  // sends the first document whole and each after it as a changeset from the one the page holds,
  // which rc-players' Wasm receiver applies to give the next document to load. A frame says the
  // screen changed: the page tells the stream, and the service sends what the page lacks once the
  // page has acked what it shows, skipping the screens it missed. Where the stream cannot open
  // (no Wasm, no socket), each frame fetches a whole document (`displayList.rc`) instead.
  // `window.rcStreamStats` counts what came, for a test or a curious reader.
  const rcStreamStats = (window.rcStreamStats = { documents: 0, changesets: 0, bytes: 0, shown: 0, shownAt: 0, errors: 0, fetched: 0 });
  let rcReceiver = null;
  function loadRcReceiver() {
    if (!rcReceiver) rcReceiver = import('/rc-player/edit-stream/rcEdits.mjs');
    return rcReceiver;
  }
  let rcStreams = 0;
  // The latest frame's seq goes with the document shown for it, as a picture's goes with it.
  // A frame that comes while one draws waits, as the latest one: its seq and its size (a rotation).
  function rcFrame(s, device, w, h, seq) {
    const rc = s.rc || (s.rc = { busy: false, again: false, seq: 0, w: 0, h: 0, chain: Promise.resolve() });
    if (rc.dropped) return;
    if (seq != null && seq > rc.seq) rc.seq = seq;
    if (w && h) { rc.w = w; rc.h = h; }
    if (renderMode === 'cmp' && rc.cmp !== null) { cmpFrame(s, rc, device); return; }
    if (rc.stream === undefined) { rcOpen(s, rc, device); return; }
    if (rc.stream === 'opening') return;
    if (rc.stream) {
      if (rc.stream.readyState === 1) rc.stream.send('frame');
      return;
    }
    if (rc.busy) { rc.again = true; return; }
    rc.busy = true;
    rcFetch(s, rc, device).catch((e) => log('render=rc: ' + (e && e.message || e))).finally(() => {
      rc.busy = false;
      if (rc.again) { rc.again = false; rcFrame(s, device); }
    });
  }
  async function rcOpen(s, rc, device) {
    rc.stream = 'opening';
    let edits;
    try { edits = await loadRcReceiver(); } catch (e) {
      if (rc.dropped) return;
      log('render=rc: no stream receiver, fetching documents (' + (e && e.message || e) + ')');
      rc.stream = null;
      rcFrame(s, device);
      return;
    }
    // The screen may have gone, or the session ended, while the receiver loaded.
    if (rc.dropped || !session) return;
    const key = 'screen-' + (++rcStreams);
    const scheme = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const socket = new WebSocket(scheme + '//' + location.host + session.statusPath + '/displayList.rcstream?device=' +
      encodeURIComponent(device) + '&viewer=1&secret=' + encodeURIComponent(session.secret));
    socket.binaryType = 'arraybuffer';
    let opened = false;
    const flush = () => {
      for (let up = edits.rcStreamUpstream(key); up; up = edits.rcStreamUpstream(key)) {
        if (socket.readyState === 1) socket.send(up);
      }
    };
    socket.onopen = () => {
      if (rc.dropped) { socket.close(); return; }
      opened = true; rc.stream = socket;
    };
    socket.onmessage = (e) => {
      if (!(e.data instanceof ArrayBuffer)) return;
      const frame = new Uint8Array(e.data);
      if (frame[0] === 0x02) rcStreamStats.documents++;
      else if (frame[0] === 0x03) rcStreamStats.changesets++;
      rcStreamStats.bytes += frame.byteLength;
      // In order, one at a time: a version is shown before the next frame is applied.
      rc.chain = rc.chain.then(async () => {
        const version = edits.rcStreamReceive(key, frame);
        if (!version) {
          const error = edits.rcStreamLastError();
          if (error) { rcStreamStats.errors++; log('render=rc: ' + error); }
          flush();
          return;
        }
        flush();
        await rcShow(s, rc, version.buffer.slice(version.byteOffset, version.byteOffset + version.byteLength), rc.seq);
        rcStreamStats.shown++; rcStreamStats.shownAt = performance.now();
        edits.rcStreamShown(key);
        flush();
      }).catch((err) => { rcStreamStats.errors++; log('render=rc: ' + (err && err.message || err)); });
    };
    rc.socket = socket;
    socket.onclose = (e) => {
      edits.rcStreamClose(key);
      if (rc.dropped || (rc.stream !== socket && rc.stream !== 'opening')) return;
      // The service closed it on purpose (the session ended, or refused it): it stays closed.
      if (opened && (e.code === 1000 || e.code === 1008)) { rc.stream = null; return; }
      // A stream that never opened falls back to documents; one that ends reopens. Either way the
      // screen is drawn now: the frame that opened it is spent, and a still screen sends no other.
      rc.stream = opened && session ? undefined : null;
      if (session) rcFrame(s, device);
    };
  }
  // Every screen's stream and framed player, closed as its screen goes: the screens are rebuilt
  // when the devices change or the session socket reconnects.
  function rcDropAll() {
    screens.forEach((s) => {
      const rc = s.rc;
      if (!rc) return;
      rc.dropped = true;
      if (rc.socket && rc.socket.readyState <= 1) rc.socket.close();
      if (rc.cmp && rc.cmp.remove) rc.cmp.remove();
    });
    screens.clear();
  }
  // Experimental (`?render=cmp`): the screen's RC stream played by rc-players' Compose
  // Multiplatform player, a Wasm app the service serves from this origin (`/rc-player/cmp/`),
  // framed over the screen. The player opens the stream itself and the service pushes each new
  // screen to it, so a frame here only makes the frame: input stays on this page (the frame takes
  // no pointer), and the picture beneath it stays hidden. Where the service has no CMP player,
  // `?render=rc` instead. `window.rcPlayerStream` in the frame counts what came.
  let cmpProbe = null;
  // The player's files fetched while the app launches, so the frame finds them in the browser's
  // cache rather than starting its ~23 MB of Wasm and fonts only once the screen's stream exists.
  // Low priority, read through and dropped: the cache keeps them (the service sends each an ETag
  // and an hour's max-age). `window.cmpPrewarm` says when they were all in, for a test.
  const CMP_FILES = ['rcPlayer.mjs', 'rcPlayer.import-object.mjs', 'rcPlayer.js-builtins.mjs',
    'js-joda.esm.js', 'skiko.mjs', 'rcPlayer.wasm', 'skiko.wasm'];
  function cmpPrewarm() {
    const base = '/rc-player/cmp/';
    const drain = (name) => fetch(base + name, { priority: 'low', credentials: 'same-origin' })
      .then(async (r) => {
        if (!r.ok || !r.body) return null;
        const reader = r.body.getReader();
        while (!(await reader.read()).done) { /* into the cache, not this page's memory */ }
        return r;
      })
      .catch(() => null);
    const fonts = fetch(base + 'fonts/fonts.json', { priority: 'low', credentials: 'same-origin' })
      .then((r) => (r.ok ? r.json() : null))
      .then((list) => {
        const files = new Set();
        for (const family of (list && list.families) || []) {
          for (const font of family.fonts || []) if (font.file) files.add('fonts/' + font.file);
        }
        return Promise.all([...files].map(drain));
      })
      .catch(() => null);
    window.cmpPrewarm = { done: false };
    Promise.all(CMP_FILES.map(drain).concat([fonts])).then(() => {
      window.cmpPrewarm = { done: true, at: performance.now() };
    });
  }
  if (renderMode === 'cmp' && cfg.cmpPlayer) cmpPrewarm();
  function cmpShown(s) { return !!(s.rc && s.rc.cmp && s.rc.cmp.remove); }
  function cmpRecording(s) { return !!recorder && cmpShown(s); }
  // Frames carry pictures only for a page that draws them: an RC mode draws the screen itself and
  // takes each frame as the signal that it changed (the service then sends the header alone), save
  // while a recording copies the pictures from beneath the CMP player's frame.
  let picturesSent = true;
  function wantPictures() { return !renderRc || (renderMode === 'cmp' && !!recorder); }
  function syncPictures() {
    const want = wantPictures();
    if (want === picturesSent) return;
    picturesSent = want;
    send({ type: 'pictures', enabled: want });
  }
  function cmpFrame(s, rc, device) {
    // The frame's size follows the device's (a rotation), as a drawn picture's would.
    if (rc.w && rc.h && (s.w !== rc.w || s.h !== rc.h)) { s.w = rc.w; s.h = rc.h; size(s); }
    if (rc.cmp) return;
    if (rc.cmp === 'checking') return;
    rc.cmp = 'checking';
    if (!cmpProbe) cmpProbe = Promise.resolve(!!cfg.cmpPlayer);
    cmpProbe.then((ok) => {
      if (rc.dropped || !session) return;
      if (!ok) {
        log('render=cmp: the service has no CMP player; playing as render=rc');
        rc.cmp = null;
        rcFrame(s, device);
        return;
      }
      const scheme = location.protocol === 'https:' ? 'wss:' : 'ws:';
      const stream = scheme + '//' + location.host + session.statusPath + '/displayList.rcstream?device=' +
        encodeURIComponent(device) + '&viewer=1&secret=' + encodeURIComponent(session.secret);
      const frame = document.createElement('iframe');
      frame.className = 'cmp';
      frame.title = (NAMES[device] || device) + ' screen';
      frame.setAttribute('tabindex', '-1');
      frame.style.cssText = 'position:absolute;inset:0;width:100%;height:100%;border:0;pointer-events:none;background:transparent';
      frame.onload = () => { s.wait.hidden = true; };
      // A Google Font a device names comes from this host's cache, once per family.
      frame.src = '/rc-player/cmp/index.html?stream=' + encodeURIComponent(stream) + '&googleFonts=/fonts/google/';
      if (s.canvas) s.canvas.style.visibility = 'hidden';
      if (s.img) s.img.style.visibility = 'hidden';
      s.screen.appendChild(frame);
      rc.cmp = frame;
    });
  }
  async function rcFetch(s, rc, device) {
    const r = await fetch(session.statusPath + '/displayList.rc?device=' + encodeURIComponent(device), {
      headers: { 'X-Simulator-Session-Secret': session.secret }, credentials: 'same-origin', cache: 'no-store' });
    if (!r.ok) throw new Error('HTTP ' + r.status);
    rcStreamStats.fetched++;
    await rcShow(s, rc, await r.arrayBuffer(), rc.seq);
    rcStreamStats.shownAt = performance.now();
  }
  async function rcShow(s, rc, bytes, seq) {
    const RC = await loadRcPlayer();
    if (!rc.canvas) {
      rc.canvas = document.createElement('canvas');
      rc.player = new RC.RcdPlayer(rc.canvas);
      rc.player.pause();
      rc.player.setDensity(1);
    }
    const width = rc.w || s.w, height = rc.h || s.h;
    if (width && height && (rc.canvas.width !== width || rc.canvas.height !== height)) {
      rc.canvas.width = width; rc.canvas.height = height;
    }
    await rc.player.loadFromArrayBuffer(bytes);
    // The first document loaded before the player knew URLs: once more.
    if (rcTeach(rc.player)) await rc.player.loadFromArrayBuffer(bytes);
    await rc.player.fontsReady();
    rc.player.repaint();
    if (s.canvas) {
      if (s.canvas.isConnected) paintFrame(s, rc.canvas, rc.canvas.width, rc.canvas.height, seq || null);
    } else {
      s.img.src = rc.canvas.toDataURL('image/png');
      s.wait.hidden = true;
    }
  }

  function onBinaryFrame(buf) {
    if (!utf8 || buf.byteLength < 2) return;
    const metaLen = new DataView(buf).getUint16(0);
    if (buf.byteLength < 2 + metaLen) return;
    let m;
    try { m = JSON.parse(utf8.decode(new Uint8Array(buf, 2, metaLen))); } catch (_) { return; }
    if (m.type === 'audio') {
      onAudioPacket(m, new DataView(buf, 2 + metaLen));
      return;
    }
    const s = screens.get(screenKey(m.device, m.display));
    if (!s) { ackFrame(m.seq); return; }
    // `?render=cmp` draws in its frame, out of a recording's reach: while one runs, the picture is
    // drawn too, unseen beneath it, for the recording to copy.
    if (renderRc && m.display == null) { rcFrame(s, m.device, m.widthPx, m.heightPx, m.seq); if (!cmpRecording(s)) { ackFrame(m.seq); return; } }
    if (m.codec === 'none') { ackFrame(m.seq); return; }
    const blob = new Blob([new Uint8Array(buf, 2 + metaLen)], { type: 'image/' + (m.codec || 'png') });
    createImageBitmap(blob).then((bmp) => {
      if (s.canvas && s.canvas.isConnected) paintFrame(s, bmp, m.widthPx, m.heightPx, m.seq);
      bmp.close();
      ackFrame(m.seq);
    }, () => { ackFrame(m.seq); });
  }

  function command(cmd, args, device) {
    const id = nextId++;
    send(Object.assign({ type: 'command', id, cmd }, device ? { device } : {}, args || {}));
    return new Promise((resolve) => pending.set(id, resolve));
  }

  // A device's own screen is keyed by the device; another of its displays (its AI glasses), shown
  // beside it, by the device and that display.
  function screenKey(device, display) { return display === undefined || display === null ? device : device + '@' + display; }

  function outerFire(cmd, args, device) { fire(cmd, args, device); }
  function fire(cmd, args, device) { send(Object.assign({ type: 'command', cmd }, device ? { device } : {}, args || {})); }

  let scenarioRecording = false;
  function downloadText(filename, text) {
    downloadBlob(filename, new Blob([text], { type: 'text/yaml;charset=utf-8' }));
  }
  function downloadBlob(filename, blob) {
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
  function updateScenarioRecordUi() {
    const btn = $('sim-record-scenario');
    if (!btn) return;
    btn.setAttribute('aria-pressed', scenarioRecording ? 'true' : 'false');
    btn.classList.toggle('recording', scenarioRecording);
    btn.textContent = scenarioRecording ? 'Stop recording scenario' : 'Record scenario';
    document.querySelector('.split').classList.toggle('recording', scenarioRecording || !!recorder);
    liveStage(null);
  }
  function toggleScenarioRecording() {
    if (!session) return;
    send({ type: 'record', action: scenarioRecording ? 'stop' : 'start' });
  }

  function onMessage(m) {
    switch (m.type) {
      case 'record': {
        scenarioRecording = !!m.recording;
        updateScenarioRecordUi();
        if (!scenarioRecording && typeof m.yaml === 'string') {
          const base = (cfg.appId || 'session').replace(/[^A-Za-z0-9._-]+/g, '-');
          downloadText(base + '-scenario.yaml', m.yaml);
          if (typeof m.stateYaml === 'string' && m.stateYaml.length > 0) {
            downloadText(base + '-scenario.state.yaml', m.stateYaml);
          }
          log('Recorded ' + (m.steps || 0) + ' scenario step(s)');
        }
        // The session as an RC stream recording, with the input and the scenario in it: a file
        // `--scenario` replays, and a player plays.
        if (!scenarioRecording && typeof m.rcrec === 'string' && session) {
          const base = (cfg.appId || 'session').replace(/[^A-Za-z0-9._-]+/g, '-');
          fetch(m.rcrec, { headers: { 'X-Simulator-Session-Secret': session.secret } })
            .then((r) => (r.ok ? r.blob() : Promise.reject(new Error('HTTP ' + r.status))))
            .then((blob) => { downloadBlob(base + '.rcrec', blob); log('Saved the session recording'); })
            .catch((e) => log('Could not save the session recording: ' + e.message));
        }
        break;
      }
      case 'stage': {
        // Each device's card shows where it is; the old progress strip stays hidden.
        onDeviceStates(m);
        $('sim-devices').classList.toggle('asleep', m.stage === 'paused' || m.stage === 'hibernated');
        $('sim-devices').dataset.label = m.label;
        asleep = m.stage === 'paused' || m.stage === 'hibernated';
        if (asleep) { stopAudioNodes(); audioLevels.clear(); updateAudioUi(); }
        liveStage(m);
        $('sim-stage-label').textContent = m.label;
        $('sim-progress').value = m.step; $('sim-progress').max = m.steps;
        $('sim-stage-elapsed').textContent = Math.round(m.elapsedMillis / 1000) + ' s';
        if (m.stage === 'failed' && m.diagnostics) log(m.diagnostics.join('\n'));
        toParent('stage', { stage: m.stage, label: m.label, step: m.step, steps: m.steps, phase: m.phase, progress: m.progress, etaMillis: m.etaMillis });
        break;
      }
      case 'lane': {
        // A lane that changes only what a device shows (a view switch) keeps the settings and
        // control panels: reloading them queues a command per panel ahead of the next frame.
        const same = lane && laneKey(lane) === laneKey(m);
        lane = m; buildDevices(m); onLanePlan(m);
        if (!same) { initDisplay(m); loadControls(m); logcatLane(m); sideLane(m); hostsLane(m); }
        statusBar();
        countdown(m.remainingMillis); toParent('lane', { mode: m.mode, devices: m.devices, commands: m.commands }); break; }
      case 'audio': {
        const view = m.pcmBase64 ? base64ToDataView(m.pcmBase64) : null;
        onAudioPacket(m, view);
        break;
      }
      case 'frame': {
        const s = screens.get(screenKey(m.device, m.display)); if (!s) { ackFrame(m.seq); break; }
        if (renderRc && m.display == null) { rcFrame(s, m.device, m.widthPx, m.heightPx, m.seq); if (!cmpRecording(s)) { ackFrame(m.seq); break; } }
        if (m.codec === 'none') { ackFrame(m.seq); break; }
        const url = 'data:image/' + (m.codec || 'png') + ';base64,' + m.dataBase64;
        if (s.canvas) {
          const i = new Image();
          i.onload = () => { if (s.canvas.isConnected) paintFrame(s, i, m.widthPx, m.heightPx, m.seq); ackFrame(m.seq); };
          i.onerror = () => ackFrame(m.seq);
          i.src = url;
        } else {
          s.img.src = url;
          if (m.widthPx && m.heightPx && (s.w !== m.widthPx || s.h !== m.heightPx)) {
            s.w = m.widthPx; s.h = m.heightPx; size(s);
          }
          s.wait.hidden = true;
          ackFrame(m.seq);
        }
        break;
      }
      case 'event': {
        const e = m.event || {};
        if (e.event === 'controls') { showPanel(m.device, e.panel); break; }
        if (e.event === 'camera') cameraEvent(m.device, e);
        if (e.event === 'microphone') micEvent(m.device, e);
        if (e.event === 'hostRequest') hostRequest(e);
        if (e.event === 'input') agentInput(m.device, e);
        log('[' + m.device + '] ' + (e.event || '?') + ' ' + JSON.stringify(Object.fromEntries(Object.entries(e).filter(([k]) => k !== 'event'))));
        toParent('event', { device: m.device, event: e });
        break;
      }
      case 'result': {
        if (m.id != null && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); }
        else if (!m.ok) log('error: ' + m.error);
        break;
      }
      case 'agents': agentsHere(m); break;
      case 'error': log('error: ' + (m.message || '')); break;
      case 'ended': if (session) forgetLaunch(session.sessionId); ended(m); break;
    }
  }

  // An app whose config asks about hosts (`hostApproval`): the first time it reaches a host off its
  // list, only the operator's page hears (`hostRequest`), and its answer lets the session, and the
  // host's egress proxy, through or not. The app's connection waits a little for it; one asked
  // again later is asked here again.
  const hostAsks = [];
  function hostsUi() {
    const box = $('sim-hosts');
    if (!box) return;
    const host = hostAsks[0];
    box.hidden = !host;
    $('sim-hosts-text').textContent = host
      ? 'The app wants to reach ' + host + (hostAsks.length > 1 ? ' (and ' + (hostAsks.length - 1) + ' more)' : '') + '.'
      : '';
  }
  function hostRequest(e) {
    if (!e.host || hostAsks.includes(e.host)) return;
    hostAsks.push(e.host);
    hostsUi();
  }
  // A page opened, or reloaded, while hosts wait for an answer: the session tells it which, as the
  // app's own retries never ask again. Only where this tier may answer, and quietly for an app that
  // does not ask about hosts.
  function hostsLane(m) {
    if (!$('sim-hosts') || (m.commands || []).indexOf('hosts') < 0) return;
    command('hosts').then((r) => {
      const hosts = (r && r.ok && r.result && r.result.hosts) || {};
      Object.keys(hosts).forEach((host) => { if (hosts[host].state === 'pending') hostRequest({ host }); });
    });
  }
  // A session's hosts are its own: none carried to the next session this page starts.
  function hostsReset() { hostAsks.length = 0; hostsUi(); }
  function answerHost(allow) {
    const host = hostAsks.shift();
    hostsUi();
    if (!host) return;
    command('hosts', allow ? { allow: host } : { deny: host }).then((r) => {
      if (r && r.ok === false) log('hosts: ' + (r.error || 'not answered'));
    });
  }
  if ($('sim-hosts')) {
    $('sim-hosts-allow').onclick = () => answerHost(true);
    $('sim-hosts-block').onclick = () => answerHost(false);
  }

  // The person's own camera, for an app that films: when the app starts streaming from a camera
  // the page asks whether to use theirs (once a session), and only then does the browser ask its
  // own permission. Frames go only while the app streams; when it stops, so does the camera, and
  // the device goes back to the scene it had.
  const cam = { choice: null, open: false, facing: 'back', device: null, stream: null, video: null, canvas: null, timer: 0, busy: false };
  function cameraUi(state, text) {
    const box = $('sim-camera');
    if (!box) return;
    box.hidden = !state;
    box.classList.toggle('live', state === 'live');
    $('sim-camera-text').textContent = text || '';
    $('sim-camera-mine').hidden = state !== 'ask';
    $('sim-camera-card').textContent = state === 'live' ? 'Stop' : 'Test card';
    $('sim-camera-card').hidden = !state;
  }
  function cameraEvent(device, e) {
    if (e.state === 'open') {
      cam.open = true; cam.device = device; cam.facing = e.facing || 'back';
      // The app turned to its other camera: the browser's matching one, without a pause between.
      if (cam.choice === 'mine' && cam.stream && cam.streamFacing !== cam.facing) stopCamera(false);
      if (cam.choice === 'mine') startCamera();
      else if (cam.choice == null) cameraUi('ask', 'The app opened its ' + cam.facing + ' camera.');
    } else if (e.state === 'closed') {
      cam.open = false;
      stopCamera(true);
      cameraUi(null);
    }
  }
  async function startCamera() {
    if (cam.stream || cam.starting) return;
    const media = navigator.mediaDevices;
    if (!media || !media.getUserMedia) { cam.choice = 'card'; cameraUi(null); log('camera: this page cannot use a camera (it needs https)'); return; }
    cam.starting = true;
    let stream;
    const facing = cam.facing;
    try {
      stream = await media.getUserMedia({ audio: false, video: { facingMode: facing === 'front' ? 'user' : 'environment', width: { ideal: 640 }, height: { ideal: 480 } } });
    } catch (err) {
      cam.starting = false; cam.choice = 'card'; cameraUi(null);
      log('camera: not shared (' + ((err && err.name) || err) + ')');
      return;
    }
    cam.starting = false;
    // The app let go of the camera while the browser asked.
    if (!cam.open || cam.choice !== 'mine' || !session) { stream.getTracks().forEach((t) => t.stop()); return; }
    // The app turned to its other camera while the browser asked: ask for that one.
    if (facing !== cam.facing) { stream.getTracks().forEach((t) => t.stop()); startCamera(); return; }
    cam.stream = stream; cam.streamFacing = facing;
    cam.video = document.createElement('video');
    cam.video.muted = true; cam.video.playsInline = true; cam.video.srcObject = stream;
    cam.video.play().catch(() => {});
    cam.canvas = document.createElement('canvas');
    cam.timer = setInterval(sendCameraFrame, 100);
    cameraUi('live', 'Sending your camera');
  }
  function sendCameraFrame() {
    const v = cam.video;
    if (!v || cam.busy || v.readyState < 2 || !v.videoWidth || !v.videoHeight) return;
    const scale = Math.min(1, 640 / Math.max(v.videoWidth, v.videoHeight));
    cam.canvas.width = Math.round(v.videoWidth * scale);
    cam.canvas.height = Math.round(v.videoHeight * scale);
    cam.canvas.getContext('2d').drawImage(v, 0, 0, cam.canvas.width, cam.canvas.height);
    cam.busy = true;
    cam.canvas.toBlob((blob) => {
      if (!blob || !cam.stream) { cam.busy = false; return; }
      const reader = new FileReader();
      reader.onload = () => {
        cam.busy = false;
        const url = String(reader.result);
        if (cam.stream) fire('camera', { frame: { base64: url.slice(url.indexOf(',') + 1) } }, cam.device);
      };
      reader.onerror = () => { cam.busy = false; };
      reader.readAsDataURL(blob);
    }, 'image/jpeg', 0.7);
  }
  function stopCamera(tellDevice) {
    clearInterval(cam.timer); cam.timer = 0; cam.busy = false;
    const was = !!cam.stream;
    if (cam.stream) cam.stream.getTracks().forEach((t) => t.stop());
    cam.stream = null; cam.video = null; cam.canvas = null;
    if (was && tellDevice && session) fire('camera', { live: false }, cam.device);
  }
  function cameraReset() { stopCamera(false); cam.choice = null; cam.open = false; cameraUi(null); }
  if ($('sim-camera')) {
    $('sim-camera-mine').onclick = () => { cam.choice = 'mine'; cameraUi('wait', 'Waiting for the browser…'); startCamera(); };
    $('sim-camera-card').onclick = () => { cam.choice = 'card'; stopCamera(true); cameraUi(null); };
  }

  // The person's own microphone, as their camera: asked when the app starts recording (once a
  // session), then the browser's permission; its sound goes as 16-bit mono at the browser's rate,
  // only while the app records.
  const mic = { choice: null, open: false, devices: new Set(), stream: null, ctx: null, node: null, starting: false };
  function micUi(state, text) {
    const box = $('sim-mic');
    if (!box) return;
    box.hidden = !state;
    box.classList.toggle('live', state === 'live');
    $('sim-mic-text').textContent = text || '';
    $('sim-mic-mine').hidden = state !== 'ask';
    $('sim-mic-quiet').textContent = state === 'live' ? 'Stop' : 'Silence';
  }
  function micEvent(device, e) {
    if (e.state === 'open') {
      // Each device recording (a phone and its watch can both) hears the person's microphone.
      mic.devices.add(device); mic.open = true;
      if (mic.choice === 'mine') startMic();
      else if (mic.choice == null) micUi('ask', 'The app is recording sound.');
    } else if (e.state === 'closed') {
      if (!mic.devices.delete(device)) return;
      if (mic.stream && session) fire('microphone', { live: false }, device);
      if (mic.devices.size) return;
      mic.open = false;
      stopMic(false);
      micUi(null);
    }
  }
  async function startMic() {
    if (mic.stream || mic.starting) return;
    const media = navigator.mediaDevices;
    const AC = window.AudioContext || window.webkitAudioContext;
    if (!media || !media.getUserMedia || !AC) { mic.choice = 'quiet'; micUi(null); log('microphone: this page cannot use a microphone (it needs https)'); return; }
    mic.starting = true;
    let stream;
    try {
      stream = await media.getUserMedia({ video: false, audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true } });
    } catch (err) {
      mic.starting = false; mic.choice = 'quiet'; micUi(null);
      log('microphone: not shared (' + ((err && err.name) || err) + ')');
      return;
    }
    mic.starting = false;
    if (!mic.open || mic.choice !== 'mine' || !session) { stream.getTracks().forEach((t) => t.stop()); return; }
    mic.stream = stream;
    mic.ctx = new AC();
    if (mic.ctx.state === 'suspended') mic.ctx.resume().catch(() => {});
    const source = mic.ctx.createMediaStreamSource(stream);
    mic.node = mic.ctx.createScriptProcessor(4096, 1, 1);
    mic.node.onaudioprocess = (ev) => {
      if (!mic.stream) return;
      const input = ev.inputBuffer.getChannelData(0);
      const bytes = new Uint8Array(input.length * 2);
      const view = new DataView(bytes.buffer);
      for (let i = 0; i < input.length; i++) view.setInt16(i * 2, Math.max(-1, Math.min(1, input[i])) * 32767, true);
      let bin = '';
      for (let i = 0; i < bytes.length; i += 0x8000) bin += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
      const args = { samples: { base64: btoa(bin) }, rate: Math.round(mic.ctx.sampleRate) };
      mic.devices.forEach((d) => fire('microphone', args, d));
    };
    source.connect(mic.node);
    // Connected so it runs; it writes nothing, so nothing is heard.
    mic.node.connect(mic.ctx.destination);
    micUi('live', 'Sending your microphone');
  }
  function stopMic(tellDevice) {
    const was = !!mic.stream;
    if (mic.node) { mic.node.onaudioprocess = null; try { mic.node.disconnect(); } catch (_) {} }
    if (mic.stream) mic.stream.getTracks().forEach((t) => t.stop());
    if (mic.ctx) mic.ctx.close().catch(() => {});
    mic.stream = null; mic.ctx = null; mic.node = null;
    if (was && tellDevice && session) mic.devices.forEach((d) => fire('microphone', { live: false }, d));
  }
  function micReset() { stopMic(false); mic.choice = null; mic.open = false; mic.devices.clear(); micUi(null); }
  if ($('sim-mic')) {
    $('sim-mic-mine').onclick = () => { mic.choice = 'mine'; micUi('wait', 'Waiting for the browser…'); startMic(); };
    $('sim-mic-quiet').onclick = () => { mic.choice = 'quiet'; stopMic(true); micUi(null); };
  }

  // Control panels: a plugin's (or the simulator's own) user-facing values, such as Health
  // Services' steps or the device's location. On the page are the featured panels (generally
  // useful whatever the app does, such as Location: collapsed until the app uses one or the person
  // opens it), the panels the app is using (each opens by itself when the app starts using it),
  // those it has used this session, and those the person added from the menu; the menu lists the
  // rest. Added panels are kept for the app in this browser (`localStorage`, `sim-panels:<appId>`),
  // and each has a × to take it off again; a featured panel taken off stays off for the app
  // (`sim-panels-off:<appId>`) until it is added again.
  const panels = new Map();
  const PINS_KEY = 'sim-panels:' + cfg.appId;
  let pins = (() => { try { const v = JSON.parse(localStorage.getItem(PINS_KEY) || '[]'); return Array.isArray(v) ? v : []; } catch (_) { return []; } })();
  function savePins() { try { localStorage.setItem(PINS_KEY, JSON.stringify(pins)); } catch (_) {} }
  const OFF_KEY = 'sim-panels-off:' + cfg.appId;
  let offs = (() => { try { const v = JSON.parse(localStorage.getItem(OFF_KEY) || '[]'); return Array.isArray(v) ? v : []; } catch (_) { return []; } })();
  function saveOffs() { try { localStorage.setItem(OFF_KEY, JSON.stringify(offs)); } catch (_) {} }
  // The panels the app has used this session, by key: kept when a new lane reloads the panels (a
  // device joining), forgotten when the session ends.
  const usedPanels = new Set();
  let controlsGen = 0;
  function controlsReset(sessionEnded) { controlsGen++; panels.forEach((e) => { try { e.player && e.player.destroy(); } catch (_) {} }); panels.clear(); if (sessionEnded) usedPanels.clear(); const root = $('sim-controls'); root.innerHTML = ''; root.hidden = true; controlsCount(); }
  const onPage = (e) => e.active || usedPanels.has(e.key) || pins.includes(e.key) || (e.featured && !offs.includes(e.key));
  function placePanel(e) {
    const shown = onPage(e);
    const wasOff = e.det.classList.contains('off');
    e.det.classList.toggle('off', !shown);
    e.unpin.hidden = e.active || !shown;
    if (shown && wasOff) fit(e);
  }
  /** What a lane's settings and control panels depend on: its devices, mode and commands. */
  function laneKey(m) {
    return JSON.stringify([m.mode, (m.devices || []).map((d) => d.device), m.commands]);
  }
  /** Starts [entry]'s document the first time it is shown. */
  function play(entry) {
    const load = entry.load;
    if (!load) return;
    entry.load = null;
    load();
  }
  function addPanel(key) {
    const e = panels.get(key); if (!e) return;
    if (!pins.includes(key)) { pins = pins.concat([key]); savePins(); }
    if (offs.includes(key)) { offs = offs.filter((k) => k !== key); saveOffs(); }
    placePanel(e);
    if (!e.det.open) { e.programmatic = true; e.det.open = true; }
    fit(e); controlsBar();
    e.det.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
  }
  function removePanel(key) {
    const e = panels.get(key); if (!e) return;
    pins = pins.filter((k) => k !== key); savePins();
    if (e.featured && !offs.includes(key)) { offs = offs.concat([key]); saveOffs(); }
    usedPanels.delete(key); placePanel(e); controlsBar();
  }
  // The menu of the panels not on the page, by title (and device, with several).
  function controlsBar() {
    const root = $('sim-controls');
    let bar = root.querySelector('.controls-bar');
    if (!bar) {
      bar = document.createElement('div'); bar.className = 'controls-bar';
      const sel = document.createElement('select'); sel.setAttribute('aria-label', 'Add a control panel');
      sel.onchange = () => { const k = sel.value; sel.value = ''; if (k) addPanel(k); };
      bar.appendChild(sel);
      root.insertBefore(bar, root.firstChild);
    }
    const sel = bar.querySelector('select');
    const off = Array.from(panels.values()).filter((e) => !onPage(e)).sort((a, b) => a.order - b.order || a.title.localeCompare(b.title));
    const several = !!(lane && lane.devices && lane.devices.length > 1);
    sel.innerHTML = '';
    const head = document.createElement('option'); head.value = '';
    head.textContent = '+ Add a control panel (' + off.length + ')…'; sel.appendChild(head);
    // With several devices, the menu groups each device's panels under its name: a panel such as
    // Location is offered once per device, and changes only the device it is added for.
    const option = (parent, e) => { const o = document.createElement('option'); o.value = e.key; o.textContent = e.title; parent.appendChild(o); };
    if (several) {
      for (const d of lane.devices) {
        const mine = off.filter((e) => e.device === d.device); if (!mine.length) continue;
        const group = document.createElement('optgroup'); group.label = NAMES[d.device] || d.device;
        mine.forEach((e) => option(group, e)); sel.appendChild(group);
      }
    } else off.forEach((e) => option(sel, e));
    bar.hidden = off.length === 0;
    controlsCount();
  }
  // The player lays a document out, once, at the canvas's size and density as it loads it: a later
  // resize or density moves the canvas but not the layout (each was laid out at the canvas's
  // default 300×150, so it drew small and cut off after its first row). So the canvas is sized to
  // the panel's width, in its own pixels at the screen's density, and the document's height, before
  // the document loads, and the document loads again when the panel's width or the density changes.
  function sizeCanvas(entry, player) {
    const w = entry.canvas.parentElement.clientWidth || entry.laidOut?.w || 320;
    const dpr = window.devicePixelRatio || 1;
    const h = entry.natural ? entry.natural.height : 64;
    player.setDensity(dpr);
    entry.canvas.width = Math.round(w * dpr); entry.canvas.height = Math.round(h * dpr);
    entry.canvas.style.width = w + 'px'; entry.canvas.style.height = h + 'px';
    return { w, h, dpr };
  }
  async function layOut(entry, player) {
    for (let i = 0; i < 2; i++) {
      const at = sizeCanvas(entry, player);
      await player.loadFromArrayBuffer(entry.bytes);
      entry.natural = player.getNaturalSize() || { width: 360, height: 64 };
      entry.laidOut = at;
      // Its height is the document's own, known once it is loaded: lay it out again if it differs.
      if (entry.natural.height === at.h) break;
    }
  }
  function fit(entry) {
    if (!entry.player || !entry.laidOut || entry.fitting) return;
    const w = entry.canvas.parentElement.clientWidth;
    const dpr = window.devicePixelRatio || 1;
    if (!w || (w === entry.laidOut.w && dpr === entry.laidOut.dpr)) return;
    const gen = entry.gen;
    entry.fitting = (async () => {
      let ok = true;
      try { await layOut(entry, entry.player); } catch (_) { ok = false; }
      entry.fitting = null;
      // A failed load is tried again on the next resize, not at once: the size it missed is unchanged.
      if (!ok || entry.gen !== gen) return;
      pushValues(entry, entry.values || {});
      entry.player.play();
      fit(entry);
    })();
  }
  window.addEventListener('resize', () => panels.forEach(fit));
  // A new lane (a paired session's watch joining, a device's commands changing as it boots) lists
  // each device's panels again and updates the page in place: a panel still offered keeps its
  // player and is not loaded again; only panels of a device that left, or that it no longer offers,
  // are taken off. A newer lane's listing supersedes an older one still in flight.
  // With several devices, each panel's summary names its device: added to panels already shown
  // when a second device joins.
  function labelDevice(sum, device) {
    if (sum.querySelector('.badge.dev')) return;
    const on = document.createElement('span'); on.className = 'badge dev'; on.textContent = NAMES[device] || device;
    const unpin = sum.querySelector('.unpin'); sum.insertBefore(on, unpin);
  }
  function dropPanel(key) {
    const e = panels.get(key); if (!e) return;
    e.gen++;
    try { e.player && e.player.destroy(); } catch (_) {}
    e.det.remove(); panels.delete(key);
  }
  async function loadControls(m) {
    const gen = ++controlsGen;
    const devices = m.commands && m.commands.indexOf('controls') >= 0 ? m.devices.map((d) => d.device) : [];
    Array.from(panels.values()).filter((e) => devices.indexOf(e.device) < 0).forEach((e) => dropPanel(e.key));
    if (m.devices.length > 1) panels.forEach((e) => labelDevice(e.det.querySelector('summary'), e.device));
    for (const device of devices) {
      const r = await command('controls', { op: 'list' }, device);
      if (gen !== controlsGen) return;
      if (!r || !r.ok || !r.result || !Array.isArray(r.result.panels)) continue;
      const listed = new Set(r.result.panels.filter((p) => p && p.id).map((p) => device + '/' + p.id));
      Array.from(panels.values()).filter((e) => e.device === device && !listed.has(e.key)).forEach((e) => dropPanel(e.key));
      r.result.panels.forEach((p) => showPanel(device, p));
    }
    if (gen !== controlsGen) return;
    if (!panels.size) $('sim-controls').hidden = true;
    controlsBar(); controlsCount();
  }
  // Logcat: each device's log, for a session whose tier may read it (the operator's: its lane lists
  // `logcat`). While open it asks the device for what was logged since its last answer, once a
  // second, and keeps the latest LOGCAT_MAX lines per device; the level and filter only choose what
  // is shown. Clear empties the view, not the device's log.
  const LOGCAT_POLL_MS = 1000, LOGCAT_FIRST_TAIL = 500, LOGCAT_MAX = 3000, LOGCAT_SHOWN = 1000;
  const LOG_LEVELS = 'VDIWEF';
  const logcat = { devices: new Map(), device: null, timer: null, busy: false, paused: false };
  function logcatOf(device) {
    let st = logcat.devices.get(device);
    if (!st) { st = { since: 0, generation: null, entries: [] }; logcat.devices.set(device, st); }
    return st;
  }
  function logcatLane(m) {
    const wrap = $('sim-logcat');
    const allowed = (m.commands || []).indexOf('logcat') >= 0 && (m.devices || []).length > 0;
    wrap.hidden = !allowed; $('sim-tab-logcat').hidden = !allowed;
    if (!allowed) { logcatStop(); return; }
    const sel = $('sim-logcat-device'); const was = sel.value; sel.innerHTML = '';
    m.devices.forEach((d) => { const o = document.createElement('option'); o.value = d.device; o.textContent = NAMES[d.device] || d.device; sel.appendChild(o); });
    if (was && m.devices.some((d) => d.device === was)) sel.value = was;
    sel.hidden = m.devices.length < 2;
    logcat.device = sel.value;
    renderLogcat();
    if (sideTab === 'logcat' && !$('sim-side').hidden) logcatStart();
  }
  function logcatStart() { if (!logcat.timer) { logcat.timer = setInterval(logcatPoll, LOGCAT_POLL_MS); logcatPoll(); } }
  function logcatStop() { clearInterval(logcat.timer); logcat.timer = null; }
  function logcatReset() {
    logcatStop(); logcat.devices.clear(); logcat.device = null;
    $('sim-logcat').hidden = true; $('sim-tab-logcat').hidden = true; $('sim-logcat-rows').textContent = ''; $('sim-logcat-status').textContent = '';
  }
  async function logcatPoll() {
    // Not while the page is hidden or the session asleep: a command wakes a paused or hibernated
    // session and counts as activity, so an unattended tab would keep it from being suspended.
    if (logcat.busy || logcat.paused || !session || !logcat.device || document.hidden || asleep) return;
    const device = logcat.device; const st = logcatOf(device);
    const args = { op: 'dump', since: st.since };
    if (st.since === 0) args.tail = LOGCAT_FIRST_TAIL;
    if (st.generation != null) args.generation = st.generation;
    logcat.busy = true;
    let r;
    try { r = await command('logcat', args, device); } finally { logcat.busy = false; }
    if (!r || !r.ok || !r.result) { $('sim-logcat-status').textContent = 'No log: ' + ((r && r.error) || 'no answer'); return; }
    const res = r.result;
    if (res.reset) st.entries = [];
    if (typeof res.next === 'number') st.since = res.next;
    if (typeof res.generation === 'number') st.generation = res.generation;
    const added = Array.isArray(res.entries) ? res.entries : [];
    if (added.length) {
      st.entries.push(...added);
      if (st.entries.length > LOGCAT_MAX) st.entries.splice(0, st.entries.length - LOGCAT_MAX);
    }
    if (device === logcat.device && (added.length || res.reset)) renderLogcat();
  }
  function renderLogcat() {
    const rows = $('sim-logcat-rows');
    const st = logcat.device ? logcatOf(logcat.device) : null;
    const atBottom = rows.scrollTop + rows.clientHeight >= rows.scrollHeight - 24;
    const min = LOG_LEVELS.indexOf($('sim-logcat-level').value);
    const needle = $('sim-logcat-filter').value.trim().toLowerCase();
    const shown = !st ? [] : st.entries.filter((e) => {
      if (LOG_LEVELS.indexOf(String(e.level || 'V')[0]) < min) return false;
      return !needle || String(e.tag || '').toLowerCase().includes(needle) || String(e.message || '').toLowerCase().includes(needle);
    });
    const frag = document.createDocumentFragment();
    shown.slice(-LOGCAT_SHOWN).forEach((e) => {
      const level = String(e.level || 'V')[0];
      const line = document.createElement('div'); line.className = 'l-' + level;
      line.textContent = (e.time || '') + ' ' + level + ' ' + (e.tag || '') + ': ' + (e.message || '');
      frag.appendChild(line);
    });
    rows.replaceChildren(frag);
    if (atBottom) rows.scrollTop = rows.scrollHeight;
    $('sim-logcat-status').textContent = !st || !st.entries.length ? (logcat.paused ? 'paused' : '')
      : shown.length + ' of ' + st.entries.length + (logcat.paused ? ' · paused' : '');
  }
  $('sim-logcat-device').addEventListener('change', (e) => { logcat.device = e.target.value; renderLogcat(); logcatPoll(); });
  $('sim-logcat-level').addEventListener('change', renderLogcat);
  $('sim-logcat-filter').addEventListener('input', renderLogcat);
  $('sim-logcat-pause').addEventListener('click', (e) => {
    logcat.paused = !logcat.paused;
    e.target.setAttribute('aria-pressed', String(logcat.paused)); e.target.textContent = logcat.paused ? 'Resume' : 'Pause';
    renderLogcat(); if (!logcat.paused) logcatPoll();
  });
  $('sim-logcat-clear').addEventListener('click', () => { if (logcat.device) logcatOf(logcat.device).entries = []; renderLogcat(); });

  // Each panel is a Remote Compose document that draws the whole panel, played by rc-players'
  // TypeScript player: the plugin's own, or one written from its controls. The simulator's values
  // are set as the document's named values; the document reports an edit as a host action named
  // for the control's key, carrying the new value, which is sent back as `controls set`. Free text
  // is the one custom component (rc:input/text). The player is loaded the first time a panel
  // needs it.
  let rcPlayer = null;
  function loadRcPlayer() {
    if (!rcPlayer) rcPlayer = Promise.all([new Promise((resolve, reject) => {
      if (window.RC && window.RC.RcdPlayer) { resolve(window.RC); return; }
      const script = document.createElement('script');
      script.src = '/rc-player/bundle.js';
      script.onload = () => (window.RC && window.RC.RcdPlayer ? resolve(window.RC) : reject(new Error('no player')));
      script.onerror = () => reject(new Error('the player did not load'));
      document.head.appendChild(script);
    }), loadRoboto()]).then(([RC]) => RC);
    return rcPlayer;
  }
  // The TypeScript player draws Android's sans-serif as `Roboto, sans-serif`, which few computers
  // other than Android and some Linux have: elsewhere a Medium (500) title fell back to a system
  // face's Regular, and a SemiBold (600) one to its Bold. The Roboto Flex the CMP player ships
  // (served beside it, where the build staged it) is named Roboto here, every weight one variable
  // file, as the device's Roboto is. Only for `?render=rc` (the control panels draw their own
  // text). Without it, or if it fails, the system's faces as before.
  function loadRoboto() {
    if (renderMode !== 'rc' || !cfg.cmpPlayer || typeof FontFace === 'undefined' || !document.fonts) return Promise.resolve();
    const face = new FontFace('Roboto', 'url(/rc-player/cmp/fonts/RobotoFlex.ttf)', { weight: '100 1000' });
    return face.load().then(() => { document.fonts.add(face); }, (e) => { log('Roboto for the RC player: ' + (e && e.message || e)); });
  }
  // An input's edit as the value `controls set` takes, or undefined while it is not one (a
  // half-typed number): the simulator checks the range again.
  function typedValue(c, raw) {
    if (c.type === 'number' || c.type === 'integer') {
      if (!/^-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][-+]?[0-9]+)?$/.test(raw)) return undefined;
      const n = Number(raw);
      return Number.isFinite(n) && n >= c.min && n <= c.max ? n : undefined;
    }
    if (c.type === 'toggle') return raw === 'true' ? true : raw === 'false' ? false : undefined;
    if (c.type === 'choice') return (c.options || []).indexOf(raw) >= 0 ? raw : undefined;
    // A text control's limit: the rc:input contract has no property for it, so the host holds it.
    if (c.type === 'text' && c.maxLength > 0 && raw.length > c.maxLength) return undefined;
    return raw;
  }
  function setControl(device, panelId, key, value) {
    command('controls', { op: 'set', panel: panelId, key: key, value: value }, device).then((r) => {
      if (r && r.ok && r.result && r.result.panel) showPanel(device, r.result.panel);
      else if (r && !r.ok) log('controls: ' + (r.error || 'refused'));
    });
  }
  // The panel's values as the document's named values (NativeControlPanelDocument's contract):
  // a float per number, 1 or 0 per toggle, text and the option's index (`<key>#index`) per choice,
  // text per status and text field, and the panel's title and whether it is in use. The TypeScript
  // host names a document's user values in full: `USER:<name>`.
  function pushValues(entry, values) {
    if (!entry.host) return;
    const set = (name, v) => entry.host.set('USER:' + name, v);
    if (entry.title != null) set('panel.title', entry.title);
    if (entry.active != null) set('panel.active', entry.active ? 1 : 0);
    for (const c of entry.controls) {
      if (entry.pending.has(c.key) || c.type === 'action') continue;
      // An explicit null is a value the panel has cleared; a key left out keeps the one shown.
      const v = values[c.key];
      if (v === undefined) continue;
      // A number the document's buttons step is a float; one too wide for a float (an exact field)
      // is text, which the host API writes as the named value's own type.
      if (c.type === 'number' || c.type === 'integer') { const n = Number(v); set(c.key, v === null || !Number.isFinite(n) ? 0 : n); }
      else if (c.type === 'toggle') set(c.key, v ? 1 : 0);
      else if (c.type === 'choice') { set(c.key, v == null ? '' : String(v)); set(c.key + '#index', (c.options || []).indexOf(v)); }
      else set(c.key, v == null ? '' : String(v));
    }
  }
  // A host action the document fired, named for a control's key, as the value `controls set`
  // takes, or undefined when it is not one the control takes: numbers go back onto their step grid
  // and range, a toggle's 1 or 0 is true or false, a choice must be one of its options.
  function actionValue(c, value) {
    if (c.type === 'number' || c.type === 'integer') {
      const n = Number(value); if (value == null || !Number.isFinite(n)) return undefined;
      const step = Number(c.step) > 0 ? Number(c.step) : 1, min = Number(c.min) || 0;
      const snapped = Number((min + Math.round((n - min) / step) * step).toPrecision(12));
      return Math.min(Number(c.max), Math.max(min, snapped));
    }
    if (c.type === 'toggle') return value == null ? undefined : Number(value) !== 0;
    if (c.type === 'choice') return (c.options || []).indexOf(value) >= 0 ? value : undefined;
    if (c.type === 'action') return true;
    return undefined;
  }
  async function playPanel(device, p, entry) {
    const gen = entry.gen;
    try {
      const RC = await loadRcPlayer();
      const r = await command('controls', { op: 'document', panel: p.id }, device);
      if (entry.gen !== gen) return;
      if (!r || !r.ok || !r.result || typeof r.result.document !== 'string') throw new Error((r && r.error) || 'no document');
      const bytes = RC.base64ToArrayBuffer(r.result.document);
      const canvas = entry.canvas;
      const player = new RC.RcdPlayer(canvas);
      const byKey = new Map(entry.controls.map((c) => [c.key, c]));
      // A typed value (free text, or a number too wide for the document's own buttons) goes to the
      // simulator once the person has finished with it: when it loses focus, on Enter, or when the
      // input reports a change (a slider let go).
      const commit = (key) => {
        const raw = entry.pending.get(key); entry.pending.delete(key);
        const c = byKey.get(key); if (!c || raw === undefined) return;
        const v = typedValue(c, raw);
        if (v !== undefined) setControl(device, p.id, key, v);
      };
      const commitAll = () => Array.from(entry.pending.keys()).forEach(commit);
      player.configureInputs({ editable: true, drafts: entry.drafts, onChange: (key, raw) => {
        const c = byKey.get(key); if (!c) return;
        entry.pending.set(key, raw);
        if (c.type !== 'text' && c.type !== 'number' && c.type !== 'integer') commit(key);
      } });
      // The player draws its inputs as DOM elements over the canvas, in its stage.
      const stage = canvas.parentElement;
      stage.addEventListener('focusout', commitAll, true);
      // An input's own commit: a plugin document's slider (rc:input/range) as it is released, a
      // typed field as it is left.
      stage.addEventListener('change', commitAll, true);
      stage.addEventListener('keydown', (e) => { if (e.key === 'Enter') commitAll(); }, true);
      entry.bytes = bytes; entry.natural = null; entry.laidOut = null;
      await layOut(entry, player);
      if (entry.gen !== gen) { try { player.destroy(); } catch (_) {} return; }
      // The page's own light or dark: the player's surface and text, as the stage's CSS sets its
      // inputs' (opaque in the panel's colour, over the player's own drawing of each control).
      player.setTheme(window.matchMedia && matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light');
      entry.player = player;
      entry.host = RC.createHostApi(player);
      entry.host.onAction('*', (value, name) => {
        const c = byKey.get(name); if (!c) return;
        const v = actionValue(c, value);
        if (v !== undefined) setControl(device, p.id, name, v);
      });
      pushValues(entry, entry.values || {});
      player.play();
      fit(entry);
    } catch (e) {
      if (entry.gen !== gen) return;
      const note = document.createElement('p'); note.className = 'muted'; note.textContent = 'These controls could not be shown: ' + (e && e.message || e);
      entry.canvas.replaceWith(note);
    }
  }
  function showPanel(device, p) {
    if (!p || !p.id) return;
    const root = $('sim-controls');
    const k = device + '/' + p.id;
    let entry = panels.get(k);
    if (!entry) {
      const det = document.createElement('details');
      const sum = document.createElement('summary');
      const title = document.createElement('strong'); title.textContent = p.title || p.id;
      const badge = document.createElement('span'); badge.className = 'badge';
      sum.append(title, badge);
      if (lane && lane.devices && lane.devices.length > 1) labelDevice(sum, device);
      const unpin = document.createElement('button'); unpin.type = 'button'; unpin.className = 'unpin'; unpin.textContent = '×';
      unpin.title = 'Remove this panel'; unpin.setAttribute('aria-label', 'Remove ' + (p.title || p.id)); unpin.hidden = true;
      unpin.addEventListener('click', (ev) => { ev.preventDefault(); ev.stopPropagation(); removePanel(k); });
      sum.appendChild(unpin);
      det.appendChild(sum);
      const canvas = document.createElement('canvas'); canvas.className = 'rc'; canvas.setAttribute('aria-label', (p.title || p.id) + ' controls');
      const stage = document.createElement('div'); stage.className = 'rc-stage'; stage.appendChild(canvas);
      det.appendChild(stage);
      entry = { key: k, device, unpin, det, badge, canvas, title: p.title || p.id, controls: p.controls || [], controlsKey: JSON.stringify(p.controls || []), gen: 0, drafts: new Map(), pending: new Map(), host: null, player: null, touched: false, active: null, featured: !!p.featured, order: p.order || 0 };
      det.addEventListener('toggle', () => { if (det.open) play(entry); fit(entry); if (entry.programmatic) { entry.programmatic = false; return; } entry.touched = true; });
      panels.set(k, entry);
      const after = Array.from(panels.values()).filter((e) => e !== entry && e.det.isConnected && e.order > entry.order).sort((a, b) => a.order - b.order)[0];
      root.insertBefore(det, after ? after.det : null);
      root.hidden = false;
      // A panel's document is fetched when it is first shown (in use, or opened): one waiting in
      // the menu costs nothing, so a session's start does not queue a command for every panel.
      entry.load = () => playPanel(device, p, entry);
      if (p.active) play(entry);
      // An added panel opens; one the app is not using waits in the menu (placed below).
      if (pins.includes(k)) { entry.programmatic = true; det.open = true; entry.touched = true; }
    } else if (p.controls && JSON.stringify(p.controls) !== entry.controlsKey) {
      // The panel was registered again with other controls (a watch face's slots and options are
      // the face's own): a new document, played in a new stage.
      entry.gen++;
      try { entry.player && entry.player.destroy(); } catch (_) {}
      entry.player = null; entry.host = null; entry.drafts = new Map(); entry.pending = new Map();
      entry.controls = p.controls; entry.controlsKey = JSON.stringify(p.controls);
      const canvas = document.createElement('canvas'); canvas.className = 'rc'; canvas.setAttribute('aria-label', (p.title || p.id) + ' controls');
      const stage = document.createElement('div'); stage.className = 'rc-stage'; stage.appendChild(canvas);
      const old = entry.det.querySelector('.rc-stage') || entry.det.querySelector('p.muted');
      if (old) old.replaceWith(stage); else entry.det.appendChild(stage);
      entry.canvas = canvas;
      entry.load = () => playPanel(device, p, entry);
      if (p.active || entry.det.open) play(entry);
    }
    entry.values = p.values || {};
    const wasActive = entry.active;
    entry.active = !!p.active;
    pushValues(entry, entry.values);
    if (wasActive !== entry.active) {
      if (entry.active) usedPanels.add(k);
      entry.det.classList.toggle('active', entry.active);
      entry.det.classList.toggle('idle', !entry.active);
      entry.badge.textContent = entry.active ? 'in use' : 'not in use';
      // Open when the app starts using it; leave it as the person left it after they toggled it.
      if (!entry.touched && entry.det.open !== entry.active) { entry.programmatic = true; entry.det.open = entry.active; }
      if (entry.active) { play(entry); toParent('controls', { device: device, panel: p.id, active: true }); }
      placePanel(entry);
      controlsBar(); controlsCount();
    }
  }
  function size(s) {
    if (!s.w || !s.h) return;
    if (fsOn && s.device === 'phone') {
      const fill = Math.min(window.innerWidth / s.w, window.innerHeight / s.h);
      s.screen.style.width = Math.round(s.w * fill) + 'px';
      s.screen.style.height = Math.round(s.h * fill) + 'px';
      return;
    }
    const maxH = Math.min(window.innerHeight - 200, s.device === 'watch' ? 360 : s.side ? 260 : 720);
    // Each device's share of the column, less its rail and the gap between devices.
    const n = screens.size || 1;
    const col = ($('sim-devices').clientWidth || window.innerWidth - 64) - 84 * n;
    const maxW = s.side ? Math.min(280, Math.max(200, col / n)) : Math.max(s.device === 'watch' ? 160 : 220, Math.min(s.device === 'watch' ? 360 : Infinity, col / n));
    const scale = Math.min(maxH / s.h, maxW / s.w, 1);
    s.screen.style.width = Math.round(s.w * scale) + 'px';
    s.screen.style.height = Math.round(s.h * scale) + 'px';
  }
  window.addEventListener('resize', () => screens.forEach(size));
  // The devices' column also changes width without the window doing so: the tools panel beside it
  // takes 320 to 400 px as its content asks (a long Inspect tree). Without sizing again, the flex
  // row squeezes a screen's width alone and the picture is drawn stretched.
  if (window.ResizeObserver) {
    let lastW = 0;
    new ResizeObserver((entries) => {
      const w = Math.round(entries[0].contentRect.width);
      if (w === lastW) return;
      lastW = w; screens.forEach(size);
      if (sideTab === 'inspect' && inspect.sel) highlight(inspect.sel, true);
    }).observe($('sim-devices'));
  }

  function key(device, name) { return command('key', { key: name }, device); }

  const foldState = new Map();
  function buildDevices(m) {
    const root = $('sim-devices'); root.querySelectorAll('.device.live').forEach((e) => e.remove()); rcDropAll();
    const allowed = new Set(m.commands);
    for (const d of m.devices) {
      const device = d.device;
      const wrap = document.createElement('div'); wrap.className = 'device live ' + device; wrap.tabIndex = 0;
      const screen = document.createElement('div'); screen.className = 'screen' + (device === 'watch' && d.round === false ? ' square' : '');
      let canvas = null, ctx = null, img = null;
      if (canBitmap) {
        canvas = document.createElement('canvas');
        canvas.setAttribute('role', 'img');
        canvas.setAttribute('aria-label', device + ' screen');
        if (d.widthPx && d.heightPx) { canvas.width = d.widthPx; canvas.height = d.heightPx; }
        ctx = canvas.getContext('2d');
        screen.appendChild(canvas);
      } else {
        img = document.createElement('img'); img.alt = device + ' screen';
        screen.appendChild(img);
      }
      const wait = document.createElement('div'); wait.className = 'wait'; wait.textContent = 'Waiting for a frame…';
      screen.appendChild(wait);
      // The device's own buttons, in a rail beside its screen, as a device's hardware keys are.
      const rail = document.createElement('div'); rail.className = 'rail'; rail.setAttribute('role', 'toolbar'); rail.setAttribute('aria-label', (NAMES[device] || device) + ' buttons'); rail.setAttribute('aria-orientation', 'vertical');
      const button = (icon, title, fn, hint) => {
        const b = document.createElement('button'); b.type = 'button'; b.innerHTML = ICONS[icon] || ''; b.title = title + (hint ? ' (' + keyLabel(hint) + ')' : ''); b.setAttribute('aria-label', title);
        b.onclick = () => { fn(); wrap.focus(); }; rail.appendChild(b); return b;
      };
      const sep = () => { if (rail.lastChild && !rail.lastChild.classList.contains('sep')) rail.appendChild(el('div', 'sep')); };
      for (const a of deviceActions(device, d, allowed, m)) {
        if (!a.rail) continue;
        if (a.sep) sep();
        button(a.rail, a.label, () => a.run(device), a.keys);
      }
      if (rail.lastChild && rail.lastChild.classList.contains('sep')) rail.lastChild.remove();
      const foot = document.createElement('div'); foot.className = 'foot';
      const name = document.createElement('div'); name.className = 'name'; name.textContent = NAMES[device] || device;
      const more = document.createElement('button'); more.type = 'button'; more.className = 'dev-more'; more.textContent = '⋯';
      more.title = (NAMES[device] || device) + ' settings'; more.setAttribute('aria-label', more.title); more.setAttribute('aria-haspopup', 'menu');
      more.onclick = (e) => { e.stopPropagation(); focusDevice(device); openMenu(more, deviceMenu(device)); };
      foot.append(name, more);
      const body = document.createElement('div'); body.className = 'body';
      body.append(screen); if (rail.children.length) body.append(rail);
      wrap.append(body);
      wrap.addEventListener('focusin', () => focusDevice(device));
      // A device with more than its own display (a phone's AI glasses): its own here, each other one
      // beside it (buildSideDisplay). A view another viewer switched to the glasses comes back.
      const own = d.displays && d.displays.length > 1 ? d.displays[0] : null;
      if (own && d.display !== undefined && d.display !== own.id) send({ type: 'view', device, display: own.id });
      wrap.appendChild(foot); root.appendChild(wrap);
      // Showing AI glasses' display: the wheel and the arrows stroke its touchpad, as on the glasses.
      const glasses = device === 'glimmer';
      const s = { device, wrap, screen, canvas, ctx, img, wait, w: own ? own.widthPx : d.widthPx, h: own ? own.heightPx : d.heightPx, drawnSeq: 0, glasses };
      screens.set(device, s); size(s);
      wireInput(s, allowed);
      if (glasses) wrap.appendChild(touchpadStrip(s, allowed));
      if (own) for (const shown of d.displays.slice(1)) buildSideDisplay(root, device, shown, allowed);
    }
    const first = screens.get(focused) || screens.values().next().value; if (first) { first.wrap.focus(); focusDevice(first.device); }
    statusBar();
  }

  const isGlassesDisplay = (shown) => shown.name === 'ProjectionDisplay';

  /** Another of [device]'s displays, beside its own: AI glasses, an external display. */
  function buildSideDisplay(root, device, shown, allowed) {
    const glasses = isGlassesDisplay(shown);
    const label = glasses ? 'Glasses' : shown.name;
    const wrap = document.createElement('div'); wrap.className = 'device live beside ' + device + (glasses ? ' glasses' : ''); wrap.tabIndex = 0;
    const screen = document.createElement('div'); screen.className = 'screen';
    let canvas = null, ctx = null, img = null;
    if (canBitmap) {
      canvas = document.createElement('canvas');
      canvas.setAttribute('role', 'img');
      canvas.setAttribute('aria-label', label + ' display');
      canvas.width = shown.widthPx; canvas.height = shown.heightPx;
      ctx = canvas.getContext('2d');
      screen.appendChild(canvas);
    } else {
      img = document.createElement('img'); img.alt = label + ' display';
      screen.appendChild(img);
    }
    const wait = document.createElement('div'); wait.className = 'wait'; wait.textContent = 'Waiting for a frame…';
    screen.appendChild(wait);
    const body = document.createElement('div'); body.className = 'body'; body.append(screen);
    const foot = document.createElement('div'); foot.className = 'foot';
    const name = document.createElement('div'); name.className = 'name'; name.textContent = label;
    foot.append(name);
    wrap.append(body);
    wrap.addEventListener('focusin', () => focusDevice(device));
    const s = { device, display: shown.id, side: true, fileKey: device + '-' + label.toLowerCase().replace(/\W+/g, '-'), wrap, screen, canvas, ctx, img, wait, w: shown.widthPx, h: shown.heightPx, drawnSeq: 0, glasses };
    screens.set(screenKey(device, shown.id), s);
    wireInput(s, allowed);
    if (glasses) wrap.appendChild(touchpadStrip(s, allowed));
    wrap.appendChild(foot); root.appendChild(wrap);
    size(s);
  }

  /**
   * The glasses' temple touchpad, under their display: a drag on it is a touch on the touchpad, at
   * the speed it was made (forward is right, as on the glasses), and its buttons play one stroke.
   */
  function touchpadStrip(s, allowed) {
    const strip = document.createElement('div'); strip.className = 'touchpad';
    if (!allowed.has('touchpad')) return strip;
    const send1 = (args) => fire('touchpad', s.display !== undefined ? Object.assign({ display: s.display }, args) : args, s.device);
    const pad = document.createElement('div'); pad.className = 'pad'; pad.setAttribute('role', 'application');
    pad.setAttribute('aria-label', 'Glasses touchpad: drag to swipe, click to tap');
    pad.title = 'Touchpad: drag to swipe, click to tap';
    const MAX_X = 1541, MAX_Y = 296;
    const at = (e) => {
      const r = pad.getBoundingClientRect();
      return {
        x: Math.round(Math.max(0, Math.min(1, (e.clientX - r.left) / (r.width || 1))) * MAX_X),
        y: Math.round(Math.max(0, Math.min(1, (e.clientY - r.top) / (r.height || 1))) * MAX_Y),
      };
    };
    let down = null;
    pad.addEventListener('pointerdown', (e) => {
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      e.preventDefault(); s.wrap.focus();
      if (asleep) { send({ type: 'wake' }); return; }
      pad.setPointerCapture(e.pointerId); down = e.pointerId; pad.classList.add('down');
      send1(Object.assign({ action: 'down' }, at(e)));
    });
    pad.addEventListener('pointermove', (e) => { if (e.pointerId === down) send1(Object.assign({ action: 'move' }, at(e))); });
    const up = (e) => {
      if (e.pointerId !== down) return;
      down = null; pad.classList.remove('down');
      send1(Object.assign({ action: 'up' }, at(e)));
      setTimeout(() => send({ type: 'requestFrame' }), 120);
    };
    pad.addEventListener('pointerup', up); pad.addEventListener('pointercancel', up);
    const keys = document.createElement('div'); keys.className = 'strokes';
    for (const [text, gesture, title] of [['◀', 'swipe_backward', 'Swipe backward (←)'], ['Tap', 'tap', 'Tap (Enter)'], ['▶', 'swipe_forward', 'Swipe forward (→)'], ['▲', 'swipe_up', 'Swipe up (↑)'], ['▼', 'swipe_down', 'Swipe down (↓)']]) {
      const b = document.createElement('button'); b.type = 'button'; b.textContent = text; b.title = title; b.setAttribute('aria-label', title);
      b.onclick = () => { send1({ gesture }); s.wrap.focus(); setTimeout(() => send({ type: 'requestFrame' }), 200); };
      keys.appendChild(b);
    }
    const hint = document.createElement('div'); hint.className = 'hint';
    hint.textContent = 'Drag to swipe, click to tap, on the display or the pad. Keys: ← → ↑ ↓ Enter, Esc Back.';
    strip.append(pad, keys, hint);
    return strip;
  }

  // The screen a mouse is over, for the key that adds a second finger (wireInput).
  let hover = null;
  const pairKey = (e) => e.altKey || (isMac ? e.metaKey : e.ctrlKey);
  const onPairKey = (e) => {
    if (!hover) return;
    // On Windows, Alt let go by itself would move the focus to the browser's menu.
    if (e.key === 'Alt') e.preventDefault();
    hover.pair(pairKey(e));
  };
  window.addEventListener('keydown', onPairKey);
  window.addEventListener('keyup', onPairKey);

  function wireInput(s, allowed) {
    // A command from this screen goes to its display: the device's own, or the one it shows beside.
    const fire = (cmd, args, device) => outerFire(cmd, s.display !== undefined ? Object.assign({ display: s.display }, args || {}) : args, device);
    const point = (e) => {
      const r = s.screen.getBoundingClientRect();
      const bw = s.screen.clientLeft, bh = s.screen.clientTop;
      const cw = s.screen.clientWidth || 1, ch = s.screen.clientHeight || 1;
      const w = s.w || 1, h = s.h || 1;
      const x = Math.max(0, Math.min(w, (e.clientX - r.left - bw) / cw * w));
      const y = Math.max(0, Math.min(h, (e.clientY - r.top - bh) / ch * h));
      return { x: Math.round(x * 10) / 10, y: Math.round(y * 10) / 10 };
    };
    const { touchStream, isMouseWheel, trackpadDrag, wheelGlide, pinchZoom } = SimGestures;
    const fingers = touchStream((m) => {
      fire('touch', m, s.device);
      if (m.action === 'up' || m.action === 'cancel') setTimeout(() => send({ type: 'requestFrame' }), 120);
    });
    // The display's pixels a CSS pixel of the page, its density and its size.
    const metrics = () => ({
      scale: (s.w || 1) / (s.screen.clientWidth || 1), w: s.w || 1, h: s.h || 1,
      density: (s.display === undefined && disp.get(s.device)?.density) || (s.w || 411) / (s.device === 'watch' ? 227 : s.w > s.h ? 891 : 411),
    });
    s.point = point;
    // Right-click: the screen's own menu, at the point clicked (a long press is press-and-hold).
    s.screen.addEventListener('contextmenu', (e) => {
      e.preventDefault(); s.wrap.focus();
      openMenu({ x: e.clientX, y: e.clientY }, screenMenu(s, point(e)));
    });
    // Glasses have no touchscreen: on their display a drag is a touchpad stroke and a click a tap.
    let glassesDown = null;
    if (s.glasses) {
      s.screen.addEventListener('pointerup', (e) => {
        if (!glassesDown || e.pointerId !== glassesDown.id) return;
        const dx = e.clientX - glassesDown.x, dy = e.clientY - glassesDown.y; glassesDown = null;
        if (!allowed.has('touchpad')) return;
        if (Math.hypot(dx, dy) < 12) stroke('tap');
        else if (Math.abs(dx) >= Math.abs(dy)) stroke(dx > 0 ? 'swipe_forward' : 'swipe_backward');
        else stroke(dy > 0 ? 'swipe_down' : 'swipe_up');
        setTimeout(() => send({ type: 'requestFrame' }), 200);
      });
    }
    s.screen.addEventListener('pointerdown', (e) => {
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      if (s.glasses && !(inspect.picking && inspect.device === s.device)) {
        e.preventDefault(); s.wrap.focus();
        if (asleep) { send({ type: 'wake' }); return; }
        s.screen.setPointerCapture(e.pointerId); glassesDown = { id: e.pointerId, x: e.clientX, y: e.clientY };
        return;
      }
      // Picking an element for Inspect: the click chooses it and goes no further.
      if (inspect.picking && inspect.device === s.device) { e.preventDefault(); inspectPick(s, point(e), true); return; }
      e.preventDefault(); s.wrap.focus();
      // A paused or sleeping session: this touch wakes it, rather than landing on a stale frame.
      if (asleep) { send({ type: 'wake' }); return; }
      s.screen.setPointerCapture(e.pointerId);
      // A hand on the screen takes it from a trackpad's swipe or a pinch still going.
      drag.cancel(e.timeStamp); pinch.cancel(e.timeStamp); glide.cancel();
      const p = point(e);
      if (e.pointerType === 'mouse' && pairKey(e)) {
        pair = { id: e.pointerId, at: p, centre: (hover && hover.over === s && hover.centre) || { x: s.w / 2, y: s.h / 2 } };
        fingers.down('mouse', p, e.timeStamp); fingers.down('mirror', mirrored(p, pair.centre), e.timeStamp);
        showPair(p, pair.centre);
        return;
      }
      fingers.down(e.pointerId, p, e.timeStamp);
    });
    s.screen.addEventListener('pointermove', (e) => {
      if (!fingers.count && inspect.picking && inspect.device === s.device) { inspectPick(s, point(e), false); return; }
      if (pair && e.pointerId === pair.id) {
        const p = point(e);
        if (e.shiftKey) { pair.centre.x += p.x - pair.at.x; pair.centre.y += p.y - pair.at.y; }
        pair.at = p;
        fingers.move('mouse', p, e.timeStamp); fingers.move('mirror', mirrored(p, pair.centre), e.timeStamp);
        showPair(p, pair.centre);
        return;
      }
      if (!fingers.has(e.pointerId)) {
        if (e.pointerType === 'mouse' && !s.glasses && s.device !== 'tv') hoverAt(e);
        return;
      }
      const all = typeof e.getCoalescedEvents === 'function' ? e.getCoalescedEvents() : [];
      for (const c of all.length ? all : [e]) fingers.move(e.pointerId, point(c), c.timeStamp);
    });
    const up = (e) => {
      if (pair && e.pointerId === pair.id) {
        const p = point(e), t = e.timeStamp;
        fingers.up('mirror', mirrored(p, pair.centre), t); fingers.up('mouse', p, t);
        pair = null; showPair(null);
        return;
      }
      fingers.up(e.pointerId, point(e), e.timeStamp);
    };
    s.screen.addEventListener('pointerup', up);
    // Taken by the browser or the system: the app sees its gesture cancelled, not a lift.
    s.screen.addEventListener('pointercancel', (e) => {
      if (!(pair && e.pointerId === pair.id) && !fingers.has(e.pointerId)) return;
      pair = null; showPair(null); fingers.cancel(e.timeStamp);
    });
    s.screen.addEventListener('pointerleave', () => { if (hover && hover.over === s) hover = null; if (!pair) showPair(null); });

    // Two fingers with a mouse: Alt (or Ctrl, Cmd on a Mac) held, the pointer is one and the other
    // mirrors it across the middle of the screen; Shift as well moves the two together. They are
    // drawn while the key is held, before the button is pressed, so it is clear where they will land.
    let pair = null, marks = null;
    const mirrored = (p, c) => ({ x: 2 * c.x - p.x, y: 2 * c.y - p.y });
    function showPair(p, centre) {
      if (!p) { if (marks) marks.forEach((m) => { m.hidden = true; }); return; }
      if (!marks) marks = [0, 1].map(() => { const m = document.createElement('div'); m.className = 'finger'; s.screen.appendChild(m); return m; });
      [p, mirrored(p, centre)].forEach((f, i) => {
        marks[i].hidden = false; marks[i].classList.toggle('down', !!pair);
        marks[i].style.left = (f.x / (s.w || 1)) * 100 + '%'; marks[i].style.top = (f.y / (s.h || 1)) * 100 + '%';
      });
    }
    // Shift moves the pair before it goes down too: the middle is wherever it was left, until the
    // key is let go.
    function hoverAt(e) {
      const at = point(e), was = hover && hover.over === s ? hover : null;
      hover = { over: s, at, pair: hoverPair, centre: was && was.centre };
      if (hover.centre && e.shiftKey) { hover.centre.x += at.x - was.at.x; hover.centre.y += at.y - was.at.y; }
      hoverPair(pairKey(e));
    }
    function hoverPair(held) {
      if (pair) return;
      if (!held || fingers.count || asleep) { hover.centre = null; showPair(null); return; }
      hover.centre = hover.centre || { x: s.w / 2, y: s.h / 2 };
      showPair(hover.at, hover.centre);
    }

    let lastStroke = 0;
    // One touchpad stroke at a time, at most one a stroke's length apart (150 ms).
    const stroke = (gesture) => {
      const now = performance.now();
      if (now - lastStroke < 150) return;
      lastStroke = now;
      fire('touchpad', { gesture }, s.device);
    };
    // The wheel (gestures.js): a trackpad's two fingers drag the content as one finger does, a
    // mouse's notches scroll it (a watch's crown turns), and a pinch is two fingers.
    const drag = trackpadDrag(fingers, metrics);
    const pinch = pinchZoom(fingers, metrics);
    const glide = wheelGlide((p, vscroll, hscroll) => {
      if (s.device !== 'watch') fire('scroll', { x: p.x, y: p.y, vscroll, hscroll, settleMs: 0 }, s.device);
      else if (vscroll) fire('rotary', { delta: Math.max(-20, Math.min(20, vscroll)), count: 1, settleMs: 0 }, s.device);
    }, metrics);
    const touchscreen = !s.glasses && s.device !== 'tv';
    const zoom = (factor, e) => { drag.cancel(e.timeStamp); glide.cancel(); pinch.by(factor, point(e), e.timeStamp); };
    let mouseWheel = false, lastWheel = -Infinity;
    s.screen.addEventListener('wheel', (e) => {
      e.preventDefault();
      if (asleep) { send({ type: 'wake' }); return; }
      const unit = e.deltaMode === 1 ? 20 : (e.deltaMode === 2 ? 480 : 1);
      // One device a gesture: a trackpad's odd event that looks like a notch is still its own.
      if (e.timeStamp - lastWheel > 300) mouseWheel = isMouseWheel(e);
      lastWheel = e.timeStamp;
      const turned = e.shiftKey && !e.deltaX;
      const dx = (turned ? e.deltaY : e.deltaX) * unit, dy = (turned ? 0 : e.deltaY) * unit;
      if (s.glasses) { if (dy && allowed.has('touchpad')) stroke(dy > 0 ? 'swipe_forward' : 'swipe_backward'); return; }
      // Browsers give a trackpad's pinch as the wheel with Ctrl held, whether or not it is.
      if (e.ctrlKey && touchscreen) { zoom(Math.exp(-(mouseWheel ? Math.sign(dy) * 20 : Math.max(-50, Math.min(50, dy))) / 100), e); return; }
      if (pinch.active) return;
      if (mouseWheel || !touchscreen) { if (!fingers.count) glide.wheel(dx, dy, point(e), e.timeStamp); return; }
      drag.wheel(dx, dy, point(e), e.timeStamp);
    }, { passive: false });
    // Safari's trackpad pinch, in events of its own. On a touch screen it sends them beside the
    // fingers' pointer events, which already are the pinch.
    let safariScale = 1;
    s.screen.addEventListener('gesturestart', (e) => { e.preventDefault(); safariScale = 1; });
    s.screen.addEventListener('gesturechange', (e) => {
      e.preventDefault();
      if (coarse || asleep || !touchscreen || !e.scale) return;
      zoom(e.scale / safariScale, e); safariScale = e.scale;
    });
    s.screen.addEventListener('gestureend', (e) => { e.preventDefault(); pinch.end(); });
    let typed = '', typedTimer = 0;
    const flushText = () => { typedTimer = 0; if (typed) { fire('text', { text: typed }, s.device); typed = ''; } };
    const KEYS = { Backspace: 'DEL', Delete: 'FORWARD_DEL', Enter: 'ENTER', Tab: 'TAB', ArrowUp: 'DPAD_UP', ArrowDown: 'DPAD_DOWN', ArrowLeft: 'DPAD_LEFT', ArrowRight: 'DPAD_RIGHT', Home: 'MOVE_HOME', End: 'MOVE_END', PageUp: 'PAGE_UP', PageDown: 'PAGE_DOWN' };
    const STROKES = { ArrowRight: 'swipe_forward', ArrowLeft: 'swipe_backward', ArrowUp: 'swipe_up', ArrowDown: 'swipe_down', Enter: 'tap', ' ': 'tap' };
    s.wrap.addEventListener('keydown', (e) => {
      if (e.metaKey || e.ctrlKey || e.altKey) return;
      if (e.key === 'Escape') { e.preventDefault(); flushText(); fire('back', {}, s.device); return; }
      if (s.glasses && STROKES[e.key] && !e.shiftKey && allowed.has('touchpad')) { e.preventDefault(); flushText(); stroke(STROKES[e.key]); return; }
      if (KEYS[e.key]) { e.preventDefault(); flushText(); fire('key', { key: KEYS[e.key] }, s.device); return; }
      if (e.key.length === 1) { e.preventDefault(); typed += e.key; if (!typedTimer) typedTimer = setTimeout(flushText, 60); }
    });
  }

  // ---- screenshots, recordings and display settings ------------------------------------------
  // All of it in this browser: a screenshot is the frame already on the canvas, at the device's own
  // pixels, and a recording is the canvases as MediaRecorder sees them. Nothing goes to the server.

  const stamp = () => new Date().toISOString().replace(/\.\d+Z$/, '').replace(/[-:]/g, '').replace('T', '-');
  const fileStem = () => String(cfg.appId).replace(/[^A-Za-z0-9._-]+/g, '_') + '-';

  function download(href, name) {
    const a = document.createElement('a'); a.href = href; a.download = name;
    document.body.appendChild(a); a.click(); a.remove();
  }

  function saveBlob(blob, name) {
    const url = URL.createObjectURL(blob);
    download(url, name);
    setTimeout(() => URL.revokeObjectURL(url), 10000);
  }

  // One PNG a device, each at its own resolution.
  function screenshot(device) {
    closeMenus();
    const when = stamp();
    screens.forEach((s) => {
      if (typeof device === 'string' && s.device !== device) return;
      const name = fileStem() + (screens.size > 1 ? (s.fileKey || s.device) + '-' : '') + when + '.png';
      if (cmpShown(s)) {
        // The CMP player draws in its frame, which a page cannot read back: the device's own.
        fetch(session.statusPath + '/screenshot?device=' + encodeURIComponent(s.device), {
          headers: { 'X-Simulator-Session-Secret': session.secret }, credentials: 'same-origin', cache: 'no-store' })
          .then((r) => (r.ok ? r.blob() : null)).then((blob) => { if (blob) saveBlob(blob, name); }, () => {});
      } else if (s.canvas) {
        if (!s.drawnSeq && s.wait && !s.wait.hidden) return;
        s.canvas.toBlob((blob) => { if (blob) saveBlob(blob, name); }, 'image/png');
      } else if (s.img && s.img.src) {
        download(s.img.src, name);
      }
    });
    log('screenshot saved');
  }

  let recorder = null, recordTimer = 0, recordRaf = 0, recordStarted = 0;
  const RECORD_MAX_MS = 10 * 60 * 1000;
  const RECORD_GAP = 24;

  function recordType() {
    if (typeof MediaRecorder !== 'function') return null;
    const types = ['video/mp4;codecs=avc1', 'video/webm;codecs=vp9', 'video/webm;codecs=vp8', 'video/webm', 'video/mp4'];
    return types.find((t) => MediaRecorder.isTypeSupported(t)) || null;
  }

  // Every device side by side on one canvas, so a paired session records as one video.
  function composeFrame(out, octx) {
    const list = Array.from(screens.values()).filter((s) => s.canvas && s.canvas.width);
    if (!list.length) return;
    const h = Math.max.apply(null, list.map((s) => s.canvas.height));
    const w = list.reduce((sum, s) => sum + s.canvas.width, 0) + RECORD_GAP * (list.length - 1);
    // Even sizes: H.264 needs them.
    const ew = w + (w % 2), eh = h + (h % 2);
    if (out.width !== ew || out.height !== eh) { out.width = ew; out.height = eh; }
    octx.fillStyle = '#000'; octx.fillRect(0, 0, ew, eh);
    let x = 0;
    for (const s of list) {
      octx.drawImage(s.canvas, x, Math.round((h - s.canvas.height) / 2));
      x += s.canvas.width + RECORD_GAP;
    }
  }

  function startRecording() {
    const type = recordType();
    if (!type || !canBitmap || typeof HTMLCanvasElement.prototype.captureStream !== 'function') {
      say('This browser cannot record video.'); return;
    }
    const out = document.createElement('canvas');
    const octx = out.getContext('2d');
    composeFrame(out, octx);
    let seen = '';
    const loop = () => {
      const key = Array.from(screens.values()).map((s) => s.drawnSeq || 0).join(',');
      if (key !== seen) { seen = key; composeFrame(out, octx); }
      recordRaf = requestAnimationFrame(loop);
    };
    let rec;
    try { rec = new MediaRecorder(out.captureStream(30), { mimeType: type, videoBitsPerSecond: 8000000 }); }
    catch (e) { say('Could not start recording: ' + e.message); return; }
    // Each recording's own: a stopped one may still be emitting its last chunks when the next starts.
    const chunks = [];
    rec.ondataavailable = (e) => { if (e.data && e.data.size) chunks.push(e.data); };
    rec.onstop = () => {
      const ext = type.indexOf('mp4') >= 0 ? 'mp4' : 'webm';
      if (chunks.length) saveBlob(new Blob(chunks, { type: type.split(';')[0] }), fileStem() + stamp() + '.' + ext);
      log('recording saved');
    };
    rec.start(1000);
    recorder = rec; recordStarted = Date.now();
    syncPictures();
    loop();
    const btn = $('sim-record'), pill = $('sim-rec-indicator');
    btn.classList.add('on'); btn.setAttribute('aria-pressed', 'true'); btn.title = 'Stop recording and save the video';
    btn.textContent = 'Stop recording video'; pill.hidden = false;
    document.querySelector('.split').classList.add('recording');
    const tick = () => {
      const left = Date.now() - recordStarted;
      if (left >= RECORD_MAX_MS) { stopRecording(); return; }
      const sec = Math.floor(left / 1000);
      pill.querySelector('span').textContent = Math.floor(sec / 60) + ':' + String(sec % 60).padStart(2, '0');
    };
    tick(); recordTimer = setInterval(tick, 500);
  }

  function stopRecording() {
    if (!recorder) return;
    const rec = recorder; recorder = null;
    syncPictures();
    cancelAnimationFrame(recordRaf); clearInterval(recordTimer);
    try { if (rec.state !== 'inactive') rec.stop(); } catch (_) {}
    const btn = $('sim-record');
    btn.classList.remove('on'); btn.setAttribute('aria-pressed', 'false'); btn.textContent = 'Record video'; btn.title = 'Record the screen as a video';
    $('sim-rec-indicator').hidden = true;
    document.querySelector('.split').classList.toggle('recording', scenarioRecording);
  }

  // The theme and font size each device has, read once it is up; each device's own menu (⋯ under
  // it) changes them. A watch takes Wear OS's font sizes (0.94× to 1.24×), not a phone's.
  const FONT_SCALES = {
    phone: [[0.85, 'Small'], [1, 'Default'], [1.15, 'Large'], [1.3, 'Larger'], [1.5, 'Huge'], [2, 'Largest']],
    watch: [[0.94, '0.94×'], [1, 'Default'], [1.06, '1.06×'], [1.12, '1.12×'], [1.18, '1.18×'], [1.24, '1.24×']],
  };
  const disp = new Map(); // device -> { night, fontScale }
  async function initDisplay(m) {
    const allowed = new Set(m.commands);
    for (const d of m.devices) if (!disp.has(d.device)) disp.set(d.device, { night: false, fontScale: 1 });
    if (!allowed.has('display')) return;
    for (const d of m.devices) {
      const r = await command('display', {}, d.device);
      if (!r || !r.ok || !r.result) continue;
      disp.set(d.device, { night: !!r.result.night, fontScale: Number(r.result.fontScale) || 1, density: Number(r.result.density) || 0 });
    }
  }
  async function displaySet(device, cmd, args) {
    const r = await command(cmd, args, device);
    if (r && !r.ok) { log('error: ' + cmd + ': ' + (r.error || '')); toast('Could not change ' + (cmd === 'uimode' ? 'the theme' : 'the font size') + ': ' + (r.error || 'refused')); return; }
    const st = disp.get(device) || {};
    if (cmd === 'uimode') st.night = args.night === 'yes';
    if (cmd === 'fontScale') st.fontScale = args.value;
    disp.set(device, st);
    setTimeout(() => send({ type: 'requestFrame' }), 300);
  }

  let timer = 0;
  function countdown(ms) {
    const until = Date.now() + ms; clearInterval(timer);
    const tick = () => {
      const left = Math.max(0, until - Date.now());
      const m = Math.floor(left / 60000), s = Math.floor(left / 1000) % 60;
      $('sim-remaining').textContent = m + ':' + String(s).padStart(2, '0') + ' left';
    };
    tick(); timer = setInterval(tick, 1000);
  }

  function ended(m) {
    if (!session) return;
    const reason = m.reason || (m.stage === 'live' ? '' : 'The session ended.');
    session = null; clearInterval(timer); $('sim-remaining').textContent = '';
    controlsReset(true); logcatReset(); cameraReset(); micReset(); hostsReset();
    audioEnabled = false; audioLevels.clear(); clearTimeout(audioDecayTimer); stopAudioNodes(); updateAudioUi();
    if (ws) { try { ws.close(); } catch (_) {} ws = null; }
    if (fsOn) exitFull();
    stopRecording(); $('sim-tools').hidden = true; $('sim-live').hidden = true; $('sim-desktop').hidden = true; sharingReset(); sideReset(); closeMenus();
    $('sim-audio').hidden = true; $('sim-stop').hidden = true; $('sim-start').hidden = false; $('sim-start').disabled = false;
    lane = null; $('sim-devices').querySelectorAll('.device.live').forEach((e) => e.remove()); rcDropAll();
    resetPlan();
    setModes(Array.from($('sim-mode').options).map((o) => o.value));
    setVersions(versionMenu.versions, versionMenu.builds, versionMenu.appId);
    say(reason || 'The session ended.');
    pending.forEach((resolve) => resolve({ ok: false, error: 'the session ended' })); pending.clear();
    toParent('ended', { stage: m.stage, code: m.code, reason });
  }

  async function stop() {
    if (!session) return;
    const s = session;
    forgetLaunch(s.sessionId);
    await fetch(cfg.api + '/sessions/' + s.sessionId, { method: 'DELETE', headers: { 'X-Simulator-Session-Secret': s.secret } }).catch(() => {});
    ended({ stage: 'closed', reason: 'You ended the session.' });
  }

  document.addEventListener('visibilitychange', () => {
    if (document.hidden) { stopAudioNodes(); audioLevels.clear(); updateAudioUi(); }
    send({ type: 'visibility', visible: !document.hidden });
  });
  // Leaving the page ends the session at once rather than after the server's reconnect grace.
  window.addEventListener('pagehide', () => {
    stopAudioNodes();
    // An embed's session ends with its page. A page's launch is left running: the server puts it to
    // sleep once nobody views it, and its ?launch= URL (a reload, a later visit) wakes it again.
    if (session && cfg.embed) fetch(cfg.api + '/sessions/' + session.sessionId, { method: 'DELETE', keepalive: true, headers: { 'X-Simulator-Session-Secret': session.secret } }).catch(() => {});
  });

  // ---- full screen on a phone ----------------------------------------------------------------------
  // A phone browser can run the app full screen at the phone's own size: the phone starts with a
  // display of this screen's size in dp and its density (`fit-WxH-DPI`, a phone profile the server
  // accepts), so a frame maps one to one onto the screen. A phone already running at another size
  // is scaled to fit. Browsers without element full screen (an iPhone's) get the same layout,
  // filling the page. A small bar keeps back, home and a way out over the app, faded once idle.

  function fitProfile() {
    const portrait = window.innerHeight >= window.innerWidth;
    const a = Math.round(Math.min(screen.width, screen.height)), b = Math.round(Math.max(screen.width, screen.height));
    const w = portrait ? a : b, h = portrait ? b : a;
    const dpi = Math.round((window.devicePixelRatio || 1) * 160);
    if (w < 240 || h < 240 || w > 1600 || h > 1600 || dpi < 120 || dpi > 640) return null;
    const id = 'fit-' + w + 'x' + h + '-' + dpi;
    let p = profileOf(id);
    if (!p) { p = { id: id, device: 'phone', label: 'This screen (' + w + '×' + h + ' dp)', w: w, h: h, round: false }; PROFILES.push(p); }
    return p;
  }

  function peekNav() {
    const n = $('sim-fs-nav'); n.classList.remove('dim');
    clearTimeout(navTimer); navTimer = setTimeout(() => n.classList.add('dim'), 3000);
  }

  async function enterFull() {
    const root = document.documentElement;
    try {
      if (root.requestFullscreen) await root.requestFullscreen({ navigationUI: 'hide' });
      else if (root.webkitRequestFullscreen) root.webkitRequestFullscreen();
    } catch (_) { /* Not offered here: the page is filled instead. */ }
    fsOn = true; document.body.classList.add('fs'); $('sim-fs-nav').hidden = false; peekNav();
    try { if (navigator.wakeLock) wakeLock = await navigator.wakeLock.request('screen'); } catch (_) {}
    const p = plan.get('phone');
    if (p && p.state === 'idle') {
      const f = fitProfile(); if (f) p.profile = f.id;
      // Full screen shows the phone alone: the other devices not started stay off the page.
      available.forEach((d) => { const o = plan.get(d); if (d !== 'phone' && o.state === 'idle') o.shown = false; });
      startDevices(['phone']);
    }
    screens.forEach(size);
  }

  function exitFull() {
    fsOn = false; document.body.classList.remove('fs'); $('sim-fs-nav').hidden = true; clearTimeout(navTimer);
    if (wakeLock) { wakeLock.release().catch(() => {}); wakeLock = null; }
    if (document.fullscreenElement && document.exitFullscreen) document.exitFullscreen().catch(() => {});
    screens.forEach(size);
  }

  document.addEventListener('fullscreenchange', () => { if (!document.fullscreenElement && fsOn) exitFull(); });
  $('sim-full').onclick = enterFull;
  $('sim-fs-nav').addEventListener('click', (e) => {
    const b = e.target.closest('button'); if (!b) return;
    peekNav();
    if (b.dataset.k === 'exit') exitFull(); else if (session) command(b.dataset.k, {}, 'phone');
  });
  $('sim-start').onclick = start;
  $('sim-audio').onclick = toggleAudio;
  $('sim-stop').onclick = stop;
  $('sim-shot').onclick = () => screenshot();
  $('sim-record').onclick = () => { closeMenus(); recorder ? stopRecording() : startRecording(); };
  $('sim-rec-indicator').onclick = stopRecording;
  $('sim-copy-shot').onclick = () => { closeMenus(); copyScreenshot(); };
  $('sim-save-rc').onclick = () => saveRc();
  if ($('sim-record-scenario')) $('sim-record-scenario').onclick = () => { closeMenus(); toggleScenarioRecording(); };

  // The embedding page's API: start, stop and commands, from the parent window alone, and only
  // when it is one of the app's listed origins. The server applies the viewer's command policy.
  window.addEventListener('message', async (e) => {
    if (!parentOrigin || e.source !== window.parent || e.origin !== parentOrigin) return;
    const m = e.data || {};
    if (m.target !== 'compose-preview-simulator') return;
    if (m.type === 'start') { if (!session) { if (m.mode) { $('sim-mode').value = m.mode; initPlan(cfg.modes.length ? cfg.modes : Array.from($('sim-mode').options).map((o) => o.value), m.mode); } start(); } return; }
    if (m.type === 'stop') { stop(); return; }
    if (m.type === 'command' && typeof m.cmd === 'string') {
      const args = Object.assign({}, m.args || {});
      const r = session ? await command(m.cmd, args, m.device) : { ok: false, error: 'no session is running' };
      toParent('result', { id: m.id, ok: r.ok, result: r.result, error: r.error });
    }
  });

  // ---- The workspace: each device's actions, the menus, the side panel, Inspect, App, the -------
  // command palette and the shortcuts. Every action is described once (deviceActions,
  // globalActions) and offered wherever it belongs: a device's rail, its menu, the screen's
  // right-click menu, the palette and the shortcuts sheet.
  const isMac = /Mac|iPhone|iPad/.test(navigator.platform || navigator.userAgent || '');
  function keyLabel(k) {
    if (!k) return '';
    const names = { Mod: isMac ? '⌘' : 'Ctrl', Alt: isMac ? '⌥' : 'Alt', Shift: isMac ? '⇧' : 'Shift', ArrowUp: '↑', ArrowDown: '↓', ArrowLeft: '←', ArrowRight: '→', Escape: 'Esc', Slash: '/', BracketLeft: '[', BracketRight: ']' };
    return k.split('+').map((p) => names[p] || p.replace(/^Key/, '').replace(/^Digit/, '')).join(isMac ? '' : '+');
  }
  document.querySelectorAll('kbd[data-mod]').forEach((k) => { k.textContent = keyLabel('Mod+' + k.textContent); });
  const svg = (body) => '<svg viewBox="0 0 20 20" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">' + body + '</svg>';
  const ICONS = {
    power: svg('<path d="M10 3v6"/><path d="M6.2 5.6a6 6 0 1 0 7.6 0"/>'),
    volUp: svg('<path d="M3 8h2.5L9 5v10l-3.5-3H3z"/><path d="M13 10h4M15 8v4"/>'),
    volDown: svg('<path d="M3 8h2.5L9 5v10l-3.5-3H3z"/><path d="M13 10h4"/>'),
    back: svg('<path d="M13.5 4.5 6.5 10l7 5.5z"/>'),
    home: svg('<circle cx="10" cy="10" r="5.5"/>'),
    recents: svg('<rect x="5" y="5" width="10" height="10" rx="1.5"/>'),
    rotate: svg('<path d="M15.5 8.5A6 6 0 1 0 15 13"/><path d="M15.8 4.5v4h-4"/>'),
    fold: svg('<path d="M4 4.5h5v11H4zM11 4.5h5v11h-5z"/>'),
    posture: svg('<path d="M3 15h7l6-8"/>'),
    crownUp: svg('<path d="m5.5 12 4.5-4.5 4.5 4.5"/>'),
    crownDown: svg('<path d="m5.5 8 4.5 4.5L14.5 8"/>'),
    stem: svg('<circle cx="9" cy="10" r="5"/><path d="M16 8v4"/>'),
    shade: svg('<path d="M4 4h12v5H4z"/><path d="M8 13l2 2 2-2"/>'),
  };

  let focused = null;
  function focusDevice(device) {
    if (!device || focused === device && screens.get(device)?.wrap.classList.contains('focused')) return;
    focused = device;
    screens.forEach((s) => s.wrap.classList.toggle('focused', s.device === device));
    statusBar();
  }
  const focusedScreen = () => screens.get(focused) || screens.values().next().value || null;
  const allowedNow = () => new Set((lane && lane.commands) || []);
  const laneDevice = (device) => ((lane && lane.devices) || []).find((d) => d.device === device) || {};
  const nudge = () => setTimeout(() => send({ type: 'requestFrame' }), 250);

  // What a device's buttons and menus offer, as actions: { id, label, keys, rail (icon), sep, run }.
  const shade = new Map();
  function deviceActions(device, d, allowed, m) {
    const out = [];
    const key = (name) => command('key', { key: name }, device).then(nudge);
    const launcher = !!(m && m.launcher);
    if (device === 'watch') {
      out.push({ id: 'back', label: 'Back', rail: 'back', keys: 'Alt+ArrowLeft', run: () => command('back', {}, device) });
      if (launcher) out.push({ id: 'home', label: 'Home', rail: 'home', keys: 'Alt+KeyH', run: () => command('home', {}, device) });
      out.push({ id: 'crownUp', label: 'Turn the crown up', rail: 'crownUp', sep: true, keys: 'Alt+ArrowUp', run: () => command('rotary', { delta: 1, count: 3 }, device) });
      out.push({ id: 'crownDown', label: 'Turn the crown down', rail: 'crownDown', keys: 'Alt+ArrowDown', run: () => command('rotary', { delta: -1, count: 3 }, device) });
      out.push({ id: 'stem', label: 'Side button', rail: 'stem', keys: 'Alt+KeyP', run: () => key('STEM_PRIMARY') });
    } else {
      out.push({ id: 'power', label: 'Power', rail: 'power', keys: 'Alt+KeyP', run: () => key('POWER') });
      out.push({ id: 'volUp', label: 'Volume up', rail: 'volUp', keys: 'Alt+ArrowUp', run: () => key('VOLUME_UP') });
      out.push({ id: 'volDown', label: 'Volume down', rail: 'volDown', keys: 'Alt+ArrowDown', run: () => key('VOLUME_DOWN') });
      out.push({ id: 'back', label: 'Back', rail: 'back', sep: true, keys: 'Alt+ArrowLeft', run: () => command('back', {}, device) });
      if (launcher) out.push({ id: 'home', label: 'Home', rail: 'home', keys: 'Alt+KeyH', run: () => command('home', {}, device) });
      if (launcher && device === 'phone') out.push({ id: 'recents', label: 'Recent apps', rail: 'recents', keys: 'Alt+KeyR', run: () => key('APP_SWITCH') });
      if (device === 'phone' && allowed.has('rotate')) out.push({ id: 'rotate', label: 'Rotate', rail: 'rotate', sep: true, keys: 'Alt+KeyO', run: () => command('rotate', {}, device) });
      // A foldable: close it to its outer screen and open it again, and turn its fold through
      // flat, half open like a book, and half open on a table. The fold as last set here is kept
      // across a new lane of the same session (a reconnect, a device added).
      if (device === 'phone' && String(d.profile || '').startsWith('foldable')) {
        const foldKey = (session ? session.sessionId : '') + '/' + device;
        const fold = foldState.get(foldKey) || { open: d.profile === 'foldable', posture: 0 };
        foldState.set(foldKey, fold);
        const postures = ['flat', 'book', 'tabletop'];
        if (allowed.has('fold') || allowed.has('device')) out.push({ id: 'fold', label: 'Fold or unfold', rail: 'fold', keys: 'Alt+KeyF', run: () => {
          fold.open = !fold.open; fold.posture = 0;
          if (allowed.has('fold')) command('fold', { value: fold.open ? 'open' : 'close' }, device);
          else command('device', { value: fold.open ? 'foldable' : 'foldable-folded' }, device);
        } });
        if (allowed.has('posture')) out.push({ id: 'posture', label: 'Posture: flat, book, tabletop', rail: 'posture', keys: 'Alt+Shift+KeyF', run: () => {
          if (!fold.open) return;
          fold.posture = (fold.posture + 1) % postures.length;
          command('posture', { value: postures[fold.posture] }, device);
        } });
      }
    }
    if (allowed.has('notifications')) out.push({ id: 'shade', label: 'Notification shade', keys: 'Alt+KeyN', run: () => {
      const open = !shade.get(device); shade.set(device, open);
      command('notifications', { op: open ? 'open' : 'close' }, device).then(nudge);
    } });
    if (device === 'phone' && allowed.has('drawer')) out.push({ id: 'drawer', label: 'App drawer', run: () => command('drawer', { action: 'open' }, device).then(nudge) });
    return out;
  }
  const actionsOf = (device) => deviceActions(device, laneDevice(device), allowedNow(), lane);

  // ---- menus ---------------------------------------------------------------------------------------
  // One floating menu (#sim-menu) for a device's ⋯, the screen's right-click and the More button;
  // items are { label, hint, checked, disabled, run } | { sep } | { head }.
  const menuEl = $('sim-menu');
  let menuOpener = null;
  function closeMenus() {
    menuEl.hidden = true; menuEl.innerHTML = '';
    $('sim-capture-menu').hidden = true; $('sim-capture-more').setAttribute('aria-expanded', 'false');
    if (menuOpener && menuOpener.setAttribute) menuOpener.setAttribute('aria-expanded', 'false');
    menuOpener = null;
  }
  function openMenu(anchor, items) {
    closeMenus();
    const list = items.filter(Boolean);
    for (const it of list) {
      if (it.sep) { if (menuEl.lastChild && !menuEl.lastChild.classList.contains('sep')) menuEl.appendChild(el('div', 'sep')); continue; }
      if (it.head) { menuEl.appendChild(el('div', 'head', it.head)); continue; }
      const b = el('button'); b.type = 'button'; b.setAttribute('role', it.checked == null ? 'menuitem' : 'menuitemcheckbox');
      if (it.checked != null) b.setAttribute('aria-checked', String(!!it.checked));
      b.append(el('span', 'check', it.checked ? '✓' : ''), el('span', null, it.label));
      if (it.hint) b.appendChild(el('span', 'hint', keyLabel(it.hint)));
      b.disabled = !!it.disabled;
      b.onclick = () => { closeMenus(); it.run(); };
      menuEl.appendChild(b);
    }
    if (menuEl.lastChild && menuEl.lastChild.classList.contains('sep')) menuEl.lastChild.remove();
    menuEl.hidden = false;
    let x, y;
    if (anchor instanceof Element) {
      const r = anchor.getBoundingClientRect(); x = r.right - menuEl.offsetWidth; y = r.bottom + 4;
      if (x < 8) x = r.left;
      menuOpener = anchor; anchor.setAttribute('aria-expanded', 'true');
    } else { x = anchor.x; y = anchor.y; }
    x = Math.max(8, Math.min(x, window.innerWidth - menuEl.offsetWidth - 8));
    if (y + menuEl.offsetHeight > window.innerHeight - 8) y = Math.max(8, (anchor instanceof Element ? anchor.getBoundingClientRect().top - 4 : y) - menuEl.offsetHeight);
    menuEl.style.left = x + 'px'; menuEl.style.top = y + 'px';
    const first = menuEl.querySelector('button:not(:disabled)'); if (first) first.focus();
  }
  function menuKeys(root, e) {
    const items = Array.from(root.querySelectorAll('button:not(:disabled)'));
    const i = items.indexOf(document.activeElement);
    if (e.key === 'ArrowDown') { e.preventDefault(); items[(i + 1) % items.length]?.focus(); }
    else if (e.key === 'ArrowUp') { e.preventDefault(); items[(i - 1 + items.length) % items.length]?.focus(); }
    else if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); const back = menuOpener; closeMenus(); if (back && back.focus) back.focus(); else focusedScreen()?.wrap.focus(); }
    else if (e.key === 'Tab') closeMenus();
  }
  menuEl.addEventListener('keydown', (e) => menuKeys(menuEl, e));
  $('sim-capture-menu').addEventListener('keydown', (e) => menuKeys($('sim-capture-menu'), e));
  document.addEventListener('pointerdown', (e) => {
    if (!menuEl.hidden && !menuEl.contains(e.target) && e.target !== menuOpener) closeMenus();
    const cm = $('sim-capture-menu');
    if (!cm.hidden && !cm.contains(e.target) && !$('sim-capture-more').contains(e.target)) closeMenus();
  }, true);
  $('sim-capture-more').onclick = () => {
    const cm = $('sim-capture-menu'); const open = cm.hidden;
    closeMenus();
    if (open) { cm.hidden = false; $('sim-capture-more').setAttribute('aria-expanded', 'true'); cm.querySelector('button')?.focus(); }
  };

  function themeItem(device) {
    const st = disp.get(device) || {};
    return allowedNow().has('uimode') ? { label: 'Dark theme', checked: !!st.night, keys: 'Alt+KeyT', run: () => displaySet(device, 'uimode', { night: st.night ? 'no' : 'yes' }) } : null;
  }
  function deviceMenu(device) {
    const allowed = allowedNow();
    const st = disp.get(device) || {};
    const acts = actionsOf(device).filter((a) => !a.rail);
    const items = [{ head: NAMES[device] || device }];
    items.push({ label: 'Save screenshot', run: () => screenshot(device) }, { label: 'Copy screenshot', run: () => copyScreenshot(device) },
      { label: 'Save as Remote Compose', run: () => saveRc(device) });
    if (acts.length) { items.push({ sep: true }); acts.forEach((a) => items.push({ label: a.label, hint: a.keys, run: () => a.run(device) })); }
    const theme = themeItem(device);
    if (theme) items.push({ sep: true }, Object.assign({ hint: theme.keys }, theme));
    if (allowed.has('fontScale')) {
      items.push({ head: 'Font size' });
      for (const [v, label] of FONT_SCALES[device === 'watch' ? 'watch' : 'phone']) {
        items.push({ label, checked: Math.abs((st.fontScale || 1) - v) < 0.01, run: () => displaySet(device, 'fontScale', { value: v }) });
      }
    }
    items.push({ sep: true });
    if (allowed.has('hierarchy')) items.push({ label: 'Inspect the screen', hint: 'Alt+KeyI', run: () => { inspect.device = device; openTab('inspect'); inspectRefresh(); } });
    if (!$('sim-tab-app').hidden) items.push({ label: 'App and device tools…', run: () => { $('sim-app-device').value = device; openTab('app'); } });
    return items;
  }
  function screenMenu(s, pt) {
    const allowed = allowedNow();
    if (s.side) {
      // A screen beside the device's own (the glasses): its input names its display, and the
      // device-wide actions (Home, rotate, inspect) stay on the device's own screen's menu.
      const at = { display: s.display };
      return [
        allowed.has('text') && navigator.clipboard && navigator.clipboard.readText ? { label: 'Paste from my clipboard', run: () => pasteHost(s.device, at) } : null,
        allowed.has('back') ? { label: 'Back', run: () => fire('back', at, s.device) } : null,
      ];
    }
    const acts = actionsOf(s.device);
    const pick = (id) => acts.find((a) => a.id === id);
    const items = [
      allowed.has('hierarchy') ? { label: 'Inspect element here', hint: 'Alt+KeyI', run: () => inspectAt(s.device, pt) } : null,
      allowed.has('text') && navigator.clipboard && navigator.clipboard.readText ? { label: 'Paste from my clipboard', run: () => pasteHost(s.device) } : null,
      { sep: true },
      { label: 'Copy screenshot', run: () => copyScreenshot(s.device) },
      { label: 'Save screenshot', hint: 'Alt+KeyS', run: () => screenshot(s.device) },
      { sep: true },
    ];
    for (const id of ['back', 'home', 'recents', 'rotate', 'fold', 'shade']) { const a = pick(id); if (a) items.push({ label: a.label, hint: a.keys, run: () => a.run(s.device) }); }
    const theme = themeItem(s.device); if (theme) items.push({ sep: true }, Object.assign({ hint: theme.keys }, theme));
    return items;
  }
  async function pasteHost(device, at) {
    try {
      const text = await navigator.clipboard.readText();
      if (text) { fire('text', Object.assign({ text: text.slice(0, 2000) }, at || {}), device); nudge(); } else toast('Your clipboard has no text.');
    } catch (_) { toast('The browser did not let the page read your clipboard.'); }
  }
  // A device's screen as a Remote Compose document (experimental): its drawing operations, with
  // their images in it, which a Remote Compose player draws at any size. The server writes it from
  // the device's display list (`displayList.rc?whole=true`).
  async function saveRc(device) {
    closeMenus();
    if (!session) return;
    const when = stamp();
    for (const s of screens.values()) {
      if (typeof device === 'string' && s.device !== device) continue;
      try {
        // A screen beside the device's own (the glasses) names its display.
        const display = s.display !== undefined ? '&display=' + encodeURIComponent(s.display) : '';
        const r = await fetch(session.statusPath + '/displayList.rc?whole=true&device=' + encodeURIComponent(s.device) + display, {
          headers: { 'X-Simulator-Session-Secret': session.secret }, credentials: 'same-origin', cache: 'no-store' });
        if (!r.ok) throw new Error('HTTP ' + r.status);
        saveBlob(await r.blob(), fileStem() + (screens.size > 1 ? (s.fileKey || s.device) + '-' : '') + when + '.rc');
      } catch (e) { toast('Could not save as Remote Compose: ' + ((e && e.message) || e)); return; }
    }
    log('Remote Compose saved');
  }

  async function copyScreenshot(device) {
    const list = Array.from(screens.values()).filter((s) => (!device || s.device === device) && s.canvas && s.drawnSeq);
    if (!list.length || typeof ClipboardItem !== 'function' || !navigator.clipboard || !navigator.clipboard.write) { toast('This browser cannot copy an image; save it instead.'); return; }
    let canvas = list[0].canvas;
    if (list.length > 1) { canvas = document.createElement('canvas'); composeFrame(canvas, canvas.getContext('2d')); }
    try {
      const blob = await new Promise((resolve) => canvas.toBlob(resolve, 'image/png'));
      await navigator.clipboard.write([new ClipboardItem({ 'image/png': blob })]);
      toast('Screenshot copied');
    } catch (e) { toast('Could not copy the screenshot: ' + ((e && e.message) || e)); }
  }
  let toastTimer = 0;
  function toast(text) {
    let t = $('sim-toast');
    if (!t) { t = el('div', 'toast'); t.id = 'sim-toast'; t.setAttribute('role', 'status'); document.body.appendChild(t); }
    t.textContent = text; t.hidden = false; clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { t.hidden = true; }, 2600);
  }

  // ---- the session bar: live state ---------------------------------------------------------------
  let lastStage = null;
  function liveStage(m) {
    if (m) lastStage = m;
    const pill = $('sim-live'); const st = lastStage ? lastStage.stage : null;
    const asleepNow = st === 'paused' || st === 'hibernated';
    pill.classList.toggle('asleep', asleepNow || (st && st !== 'live'));
    let label = st === 'live' || !st ? 'Live' : asleepNow ? 'Asleep' : st === 'failed' ? 'Failed' : 'Starting';
    if (scenarioRecording && label === 'Live') label = 'Live · recording scenario';
    $('sim-live-label').textContent = label;
  }

  // ---- the status bar ----------------------------------------------------------------------------
  function statusBar() {
    const bar = $('sim-statusbar');
    const s = focusedScreen();
    bar.hidden = !session || !s || fsOn;
    if (bar.hidden) return;
    const d = laneDevice(s.device);
    const parts = [NAMES[s.device] || s.device];
    if (s.w && s.h) parts.push(s.w + '×' + s.h + ' px');
    if (d.profile) { const p = profileOf(d.profile); if (p) parts.push(p.label); }
    $('sim-status-device').textContent = parts.join(' · ');
    renderLink();
    $('sim-status-keys').textContent = (screens.size > 1 ? 'Typing goes to the ' + (NAMES[s.device] || s.device).toLowerCase() + ' · ' : 'Click to tap, type to type · ') + 'right-click for more';
  }
  // A quiet way to try the screen drawn by rc-players' Wasm player (`?render=cmp`), and back. A
  // link, not a switch: the reload wakes the same launch (`?launch=`), and the page it opens keeps
  // the choice (`sim-render`, above), back being `?render=pictures`. Shown only where the service
  // has that player (the page's config says), and not in an embed, whose sessions do not outlive the page.
  function renderLink() {
    const a = $('sim-status-render');
    if (cfg.embed) return;
    if (!cfg.cmpPlayer) return;
    // From the address as it is now: it gains `?launch=` once the session starts.
    const to = new URLSearchParams(params);
    // From either RC player, back to the pictures: the TypeScript one (`rc`) has no link of its own.
    const cmp = renderMode !== null;
    to.set('render', cmp ? 'pictures' : 'cmp');
    a.href = location.pathname + (to.toString() ? '?' + to : '') + location.hash;
    // Says how the screen is drawn now, then where the link goes: a bare "Pictures" in an RC mode
    // read as the mode in use.
    a.textContent = renderMode === 'cmp' ? 'Wasm player · back to pictures'
      : renderMode === 'rc' ? 'RC player · back to pictures' : 'Pictures · try the Wasm player';
    a.title = cmp ? 'The screen is drawn from its RC stream by ' + (renderMode === 'cmp' ? 'the Compose Multiplatform (Wasm) player' : 'the TypeScript Remote Compose player')
        + '. Show the device\'s own pictures again (the default)'
      : 'The screen is the device\'s own pictures. Experimental: draw it with the Compose Multiplatform player, compiled to Wasm, from its RC stream';
    a.hidden = false;
  }
  renderLink();
  $('sim-status-render').addEventListener('click', renderLink);
  $('sim-status-palette').onclick = () => openPalette();
  $('sim-status-help').onclick = () => openKeys();

  // ---- the side panel ----------------------------------------------------------------------------
  const SIDE_KEY = 'sim-side-closed';
  let sideTab = 'controls';
  // Closed until the person opens it (the Tools button, Alt+B or a command); then it is remembered.
  let sideClosed = (() => { try { return localStorage.getItem(SIDE_KEY) !== '0'; } catch (_) { return true; } })();
  const TABS = ['controls', 'logcat', 'inspect', 'app', 'storage', 'events'];
  const tabButton = (name) => $('sim-tab-' + name);
  const visibleTabs = () => TABS.filter((t) => tabButton(t) && !tabButton(t).hidden);
  let reopen = null;
  function showSide(on) {
    const side = $('sim-side');
    side.hidden = !on;
    $('sim-workspace').classList.toggle('with-side', on);
    if (!reopen) {
      // Opened from the status bar, out of the way: the panel is for when it is wanted.
      reopen = $('sim-status-tools'); reopen.title = 'Show the tools panel: controls, Logcat, Inspect, App, Storage';
      reopen.querySelector('kbd').textContent = keyLabel('Alt+KeyB');
      reopen.onclick = () => setSideClosed(false);
    }
    reopen.hidden = on || !session || !visibleTabs().length;
    if (on && sideTab === 'logcat') logcatStart(); else if (!on) logcatStop();
    requestAnimationFrame(() => { screens.forEach(size); panels.forEach(fit); });
  }
  function setSideClosed(closed) {
    sideClosed = closed;
    try { localStorage.setItem(SIDE_KEY, closed ? '1' : '0'); } catch (_) {}
    showSide(!closed && !!session && visibleTabs().length > 0);
  }
  function selectTab(name) {
    if (!tabButton(name) || tabButton(name).hidden) name = visibleTabs()[0];
    if (!name) return;
    sideTab = name;
    for (const t of TABS) {
      const b = tabButton(t); if (!b) continue;
      b.setAttribute('aria-selected', String(t === name)); b.tabIndex = t === name ? 0 : -1;
      $('sim-pane-' + t).hidden = t !== name;
    }
    if (name === 'logcat' && !$('sim-side').hidden) logcatStart(); else logcatStop();
    if (name === 'controls') requestAnimationFrame(() => panels.forEach(fit));
    if (name === 'storage' && !storage.stores.length && !storage.busy) storageRefresh();
    if (name !== 'inspect') { inspectPicking(false); highlight(null); } else highlight(inspect.sel, true);
  }
  function openTab(name) { if ($('sim-side').hidden) setSideClosed(false); selectTab(name); }
  document.querySelector('#sim-side .tabs').addEventListener('click', (e) => { const b = e.target.closest('[role=tab]'); if (b) selectTab(b.dataset.tab); });
  document.querySelector('#sim-side .tabs').addEventListener('keydown', (e) => {
    if (e.key !== 'ArrowRight' && e.key !== 'ArrowLeft') return;
    const v = visibleTabs(); const i = v.indexOf(sideTab);
    const next = v[(i + (e.key === 'ArrowRight' ? 1 : v.length - 1)) % v.length];
    selectTab(next); tabButton(next).focus(); e.preventDefault();
  });
  $('sim-side-close').onclick = () => setSideClosed(true);
  const APP_COMMANDS = ['startActivity', 'launch', 'recreate', 'kill', 'forceStop', 'clearData', 'permissions', 'network', 'qualifiers', 'timezone', 'clipboard', 'notifications'];
  // Whether [device] takes [cmd]: `commandDevices` names the devices of a command that is not for all.
  const takes = (m, cmd, device) => (m.commands || []).includes(cmd) && (!(m.commandDevices || {})[cmd] || m.commandDevices[cmd].includes(device));
  const appDevices = (m) => m.devices.filter((d) => APP_COMMANDS.some((x) => takes(m, x, d.device)));
  function fillDevices(sel, m) {
    const was = sel.value; sel.innerHTML = '';
    m.devices.forEach((d) => { const o = el('option', null, NAMES[d.device] || d.device); o.value = d.device; sel.appendChild(o); });
    if (was && m.devices.some((d) => d.device === was)) sel.value = was;
    sel.hidden = m.devices.length < 2;
  }
  function sideLane(m) {
    const c = new Set(m.commands || []);
    tabButton('controls').hidden = !c.has('controls');
    tabButton('inspect').hidden = !c.has('hierarchy');
    // The Compose tree, where this tier may read it: else the view hierarchy alone.
    $('sim-inspect-mode').hidden = !c.has('composition') && !c.has('data') && !c.has('theme');
    $('sim-inspect-compose').hidden = !c.has('composition');
    $('sim-inspect-layout-mode').hidden = !c.has('data');
    $('sim-inspect-heat-mode').hidden = !c.has('data');
    $('sim-inspect-theme-mode').hidden = !c.has('theme');
    if (inspect.mode !== 'views' && !c.has(INSPECT_COMMANDS[inspect.mode])) inspectMode('views');
    tabButton('app').hidden = !appDevices(m).length;
    tabButton('storage').hidden = !c.has('prefs') && !c.has('db');
    fillDevices($('sim-inspect-device'), m); fillDevices($('sim-app-device'), { devices: appDevices(m) }); fillDevices($('sim-storage-device'), m);
    inspect.device = $('sim-inspect-device').value;
    renderAppTools(m);
    selectTab(sideTab);
    showSide(!sideClosed && visibleTabs().length > 0);
  }
  function sideReset() {
    inspectReset();
    ['controls', 'inspect', 'app', 'storage'].forEach((t) => { tabButton(t).hidden = true; });
    storageReset();
    $('sim-app').innerHTML = '';
    showSide(false);
  }
  function controlsCount() {
    const shown = Array.from(panels.values()).filter((e) => onPage(e));
    const inUse = shown.filter((e) => e.active).length;
    $('sim-controls-empty').hidden = shown.length > 0 || panels.size > 0;
    const b = tabButton('controls'); let c = b.querySelector('.count');
    if (inUse && sideTab !== 'controls') { if (!c) { c = el('span', 'count'); b.appendChild(c); } c.textContent = String(inUse); c.title = inUse + ' in use'; }
    else if (c) c.remove();
  }

  // ---- Storage: the app's SharedPreferences, DataStore files and SQLite databases --------------
  // At the operator tier (`prefs`, `datastore`, `db`). Refresh lists the stores; a preferences
  // store shows each key, its type and value, each value edited in place (Enter saves, as the type
  // it had) or removed; a Proto DataStore shows its decoded message; a database its tables, and a
  // query's rows. Stores are named, never given as paths: the service refuses a path.
  const storage = { stores: [], busy: false, framework: null };
  const FRAMEWORKS = { 'react-native': 'React Native', flutter: 'Flutter' };
  const storageDevice = () => $('sim-storage-device').value || focused;
  function storageStatus(text, error) { const s = $('sim-storage-status'); s.textContent = text || ''; s.classList.toggle('err', !!error); }
  function storageReset() { storage.stores = []; $('sim-storage-store').innerHTML = ''; $('sim-storage').innerHTML = '<p class="muted empty">The app\'s SharedPreferences, DataStore files and SQLite databases. Refresh to read them.</p>'; storageStatus(''); }
  async function storageCommand(cmd, args) {
    const r = await command(cmd, args, storageDevice());
    if (!r || !r.ok) { storageStatus((r && r.error) || 'no answer', true); return null; }
    return r.result || {};
  }
  async function storageRefresh() {
    if (storage.busy || !session) return;
    storage.busy = true; storageStatus('Reading…');
    try {
      const c = new Set((lane && lane.commands) || []);
      const stores = [];
      if (c.has('prefs')) {
        const p = await storageCommand('prefs', { op: 'list' });
        if (p) {
          (p.sharedPreferences || []).forEach((n) => stores.push({ kind: 'prefs', name: n, group: 'SharedPreferences' }));
          (p.dataStores || []).forEach((n) => stores.push({ kind: 'datastore', name: n, group: 'Preferences DataStore' }));
          (p.protoDataStores || []).forEach((n) => stores.push({ kind: 'proto', name: n, group: 'Proto DataStore' }));
          // A framework's own stores: the simulator lists them only for an app built with it.
          (p.mmkv || []).forEach((n) => stores.push({ kind: 'mmkv', name: n, group: 'MMKV (React Native)' }));
          storage.framework = p.framework || null;
        }
      }
      if (c.has('db')) {
        const d = await storageCommand('db', {});
        // A database outside `databases/` is named by its host path, which the service hides and
        // the `db` command will not take: it is not listed.
        if (d) (d.databases || []).filter((db) => /^(:memory:[0-9]*|[^/.…][^/…]*)$/.test(db.name || '')).forEach((db) => stores.push({ kind: 'db', name: db.name, group: 'Databases', info: db }));
      }
      storage.stores = stores;
      const sel = $('sim-storage-store'); const was = sel.value; sel.innerHTML = '';
      const groups = new Map();
      stores.forEach((st, i) => {
        let g = groups.get(st.group);
        if (!g) { g = el('optgroup'); g.label = st.group; groups.set(st.group, g); sel.appendChild(g); }
        const o = el('option', null, st.name + (st.info && st.info.open ? ' (open)' : '')); o.value = st.kind + ':' + st.name; g.appendChild(o);
      });
      if (was && stores.some((st) => st.kind + ':' + st.name === was)) sel.value = was;
      if (!stores.length) { $('sim-storage').innerHTML = '<p class="muted empty">The app has no preferences, DataStore files or databases yet.</p>'; storageStatus(''); return; }
      storageStatus(stores.length + (stores.length === 1 ? ' store' : ' stores') + (FRAMEWORKS[storage.framework] ? ' · ' + FRAMEWORKS[storage.framework] : ''));
      await storageShow();
    } finally { storage.busy = false; }
  }
  function storageSelected() {
    const v = $('sim-storage-store').value; if (!v) return null;
    return storage.stores.find((st) => st.kind + ':' + st.name === v) || null;
  }
  async function storageShow() {
    const st = storageSelected(); const root = $('sim-storage');
    if (!st) return;
    if (st.kind === 'db') { storageDatabase(st, root); return; }
    if (st.kind === 'proto') {
      const r = await storageCommand('prefs', { op: 'get', store: 'proto', name: st.name });
      if (!r) return;
      root.innerHTML = '';
      root.appendChild(el('pre', null, JSON.stringify(r.proto != null ? r.proto : {}, null, 2)));
      return;
    }
    if (st.kind === 'mmkv') {
      const r = await storageCommand('prefs', { op: 'get', store: 'mmkv', name: st.name });
      if (!r) return;
      storagePrefs(st, 'mmkv', r.entries || {}, root, true);
      if (r.unreadable) root.appendChild(el('p', 'err', r.unreadable));
      return;
    }
    const store = st.kind === 'datastore' ? 'datastore' : 'sharedprefs';
    const r = await storageCommand('prefs', { op: 'get', store, name: st.name });
    if (!r) return;
    storagePrefs(st, store, r.entries || {}, root);
  }
  // A value as text to edit, and back as the type the key had.
  const PREF_TYPES = ['string', 'boolean', 'int', 'long', 'float', 'double', 'stringset'];
  function prefText(type, value) { return type === 'stringset' ? JSON.stringify(value || []) : value == null ? '' : String(value); }
  function prefValue(type, text) {
    switch (type) {
      case 'boolean': if (text === 'true' || text === 'false') return text === 'true'; return undefined;
      // Past 2^53 a JavaScript number is not the integer typed: refused rather than rounded.
      case 'int': case 'long': { const t = text.trim(); return /^-?[0-9]+$/.test(t) && Number.isSafeInteger(Number(t)) ? Number(t) : undefined; }
      case 'float': case 'double': { const n = Number(text.trim()); return text.trim() && isFinite(n) ? n : undefined; }
      case 'stringset': try { const a = JSON.parse(text); return Array.isArray(a) && a.every((x) => typeof x === 'string') ? a : undefined; } catch (_) { return undefined; }
      default: return text;
    }
  }
  // A read-only store (MMKV, which the app's native code has mapped) shows its values as text.
  function storagePrefs(st, store, entries, root, readOnly) {
    root.innerHTML = '';
    const keys = Object.keys(entries).sort();
    storageStatus(keys.length + (keys.length === 1 ? ' key' : ' keys') + (FRAMEWORKS[storage.framework] ? ' · ' + FRAMEWORKS[storage.framework] : ''));
    const grid = el('div', 'grid'); const table = el('table', 'kv'); grid.appendChild(table);
    const cols = el('colgroup'); ['k', 't', 'v', 'x'].forEach((c) => cols.appendChild(el('col', c))); table.appendChild(cols);
    const head = el('tr'); ['Key', 'Type', 'Value', ''].forEach((h) => head.appendChild(el('th', null, h))); table.appendChild(head);
    const save = async (key, type, input) => {
      const value = prefValue(type, input.value);
      if (value === undefined) { storageStatus('Not a ' + type + ': ' + input.value, true); return; }
      const r = await storageCommand('prefs', { op: 'set', store, name: st.name, key, valueType: type, value });
      if (r) { nudge(); await storageShow(); storageStatus('Saved ' + key); }
    };
    keys.forEach((key) => {
      // The simulator names a string set `stringSet`; the policy and this page take `stringset`.
      const e = entries[key] || {}; const type = String(e.type || 'string').toLowerCase();
      const tr = el('tr');
      const kc = el('td', 'k', key); kc.title = key; tr.appendChild(kc); tr.appendChild(el('td', 't', type));
      if (readOnly) {
        const v = el('td', 'v', prefText(type, e.value)); v.title = v.textContent; tr.appendChild(v); tr.appendChild(el('td'));
        table.appendChild(tr); return;
      }
      const td = el('td', 'v'); const input = el('input'); input.type = 'text'; input.value = prefText(type, e.value); input.setAttribute('aria-label', key);
      // A long past 2^53 lost its last digits when this page parsed it: shown, never saved back.
      if ((type === 'long' || type === 'int') && typeof e.value === 'number' && !Number.isSafeInteger(e.value)) {
        input.readOnly = true; input.title = 'Too large to edit here without changing it';
      }
      input.addEventListener('keydown', (ev) => { if (ev.key === 'Enter' && !input.readOnly) save(key, type, input); if (ev.key === 'Escape') input.value = prefText(type, e.value); });
      td.appendChild(input); tr.appendChild(td);
      const x = el('button', 'x', '✕'); x.type = 'button'; x.title = 'Remove ' + key; x.setAttribute('aria-label', 'Remove ' + key);
      x.onclick = async () => { const r = await storageCommand('prefs', { op: 'remove', store, name: st.name, key }); if (r) { nudge(); await storageShow(); storageStatus('Removed ' + key); } };
      const tx = el('td'); tx.appendChild(x); tr.appendChild(tx);
      table.appendChild(tr);
    });
    if (readOnly) {
      root.appendChild(grid);
      root.appendChild(el('p', 'muted', keys.length ? 'Read-only: the app\'s native code has this store mapped. MMKV keeps no types, so each is shown as what it most likely is.' : 'Empty.'));
      return;
    }
    // A new key.
    const add = el('tr');
    const k = el('input'); k.type = 'text'; k.placeholder = 'new key'; k.setAttribute('aria-label', 'New key');
    const t = el('select'); t.setAttribute('aria-label', 'Type'); PREF_TYPES.forEach((x) => { const o = el('option', null, x); o.value = x; t.appendChild(o); });
    const v = el('input'); v.type = 'text'; v.placeholder = 'value'; v.setAttribute('aria-label', 'New value');
    const ok = el('button', 'x', '+'); ok.type = 'button'; ok.title = 'Add the key'; ok.setAttribute('aria-label', 'Add the key');
    ok.onclick = () => { if (k.value.trim()) save(k.value.trim(), t.value, v); };
    v.addEventListener('keydown', (ev) => { if (ev.key === 'Enter') ok.onclick(); });
    [k, t, v, ok].forEach((n) => { const td = el('td', n === v ? 'v' : null); td.appendChild(n); add.appendChild(td); });
    table.appendChild(add);
    root.appendChild(grid);
    if (!keys.length) root.appendChild(el('p', 'muted', 'Empty.'));
  }
  function storageDatabase(st, root) {
    root.innerHTML = '';
    const info = st.info || {};
    const tables = (info.tables || []).filter((t) => !t.internal);
    const bar = el('div', 'row2');
    const tsel = el('select'); tsel.setAttribute('aria-label', 'Table');
    tables.forEach((t) => { const o = el('option', null, t.name + (t.type === 'view' ? ' (view)' : '')); o.value = t.name; tsel.appendChild(o); });
    bar.appendChild(tsel);
    const write = el('label', 'check'); const wbox = el('input'); wbox.type = 'checkbox'; write.appendChild(wbox); write.appendChild(document.createTextNode(' Allow changes')); write.title = 'Run statements that change the database (INSERT, UPDATE, DELETE, …)';
    const runBtn = el('button', 'primary', 'Run'); runBtn.type = 'button';
    bar.appendChild(runBtn); bar.appendChild(write);
    const meta = el('span', 'muted', [info.room ? 'Room' : null, info.version != null ? 'version ' + info.version : null, info.open ? 'open in the app' : null].filter(Boolean).join(' · '));
    bar.appendChild(meta);
    const sql = el('textarea'); sql.setAttribute('aria-label', 'SQL'); sql.spellcheck = false;
    const quote = (n) => '"' + String(n).replace(/"/g, '""') + '"';
    const pick = () => { if (tsel.value) sql.value = 'SELECT * FROM ' + quote(tsel.value) + ' LIMIT 100'; };
    const grid = el('div', 'grid');
    const run = async () => {
      const text = sql.value.trim(); if (!text) return;
      const r = await storageCommand('db', { name: st.name, sql: text, limit: 500, write: wbox.checked });
      if (!r) return;
      grid.innerHTML = '';
      if (Array.isArray(r.columns)) {
        const table = el('table'); const head = el('tr');
        r.columns.forEach((c) => head.appendChild(el('th', null, c))); table.appendChild(head);
        (r.rows || []).forEach((row) => {
          const tr = el('tr');
          row.forEach((v) => {
            const td = el('td', v === null ? 'null' : null, v === null ? 'NULL' : typeof v === 'object' ? (v.base64 != null ? 'BLOB (' + Math.floor(v.base64.length * 3 / 4) + ' bytes)' : JSON.stringify(v)) : String(v));
            td.title = td.textContent; tr.appendChild(td);
          });
          table.appendChild(tr);
        });
        grid.appendChild(table);
        storageStatus((r.count || 0) + (r.count === 1 ? ' row' : ' rows') + (r.truncated ? ' (first 500)' : ''));
      } else {
        storageStatus(r.changes != null ? r.changes + ' changed' : 'Done');
        nudge();
      }
    };
    runBtn.onclick = run;
    sql.addEventListener('keydown', (ev) => { if (ev.key === 'Enter' && (ev.metaKey || ev.ctrlKey)) { ev.preventDefault(); run(); } });
    tsel.addEventListener('change', () => { pick(); run(); });
    root.appendChild(bar); root.appendChild(sql); root.appendChild(grid);
    if (info.error) root.appendChild(el('p', 'err', info.error));
    if (!tables.length) { root.appendChild(el('p', 'muted', 'No tables.')); return; }
    pick(); run();
  }
  $('sim-storage-refresh').addEventListener('click', storageRefresh);
  $('sim-storage-store').addEventListener('change', storageShow);
  $('sim-storage-device').addEventListener('change', () => { storageReset(); storageRefresh(); });

  // ---- Inspect: the view hierarchy, its nodes drawn on the screen -------------------------------
  // Views: the windows' views and Compose semantics (`hierarchy`). Compose: the composables
  // (`composition`), each with the screen its layouts take and, while counting, its compositions.
  // Layout: compose-preview-daemon's layout inspector (`data`, `layout/inspector`), each layout node
  // with its size, its modifiers and the design tokens they resolve to.
  // Recompose: compose-preview-daemon's recomposition counts (`data`, `compose/recomposition`),
  // recorded while the app runs: each composable that recomposed, how often and why, and the
  // screen coloured by it.
  // Theme: the Material themes and fonts on screen (`theme`), their colours, type, shapes.
  const inspect = { device: null, windows: null, nodes: [], sel: null, picking: false, busy: false, again: null, mode: 'views', compose: null, lib: false, poll: 0, theme: null, heat: null, heatPoll: 0 };
  const INSPECT_COMMANDS = { views: 'hierarchy', compose: 'composition', layout: 'data', heat: 'data', theme: 'theme' };
  const INSPECT_KINDS = { layout: 'layout/inspector', heat: 'compose/recomposition' };
  const INSPECT_EMPTY = { views: 'Refresh to read what is on screen, then hover a row to see it on the device.', compose: 'Refresh to read the composables on screen, then hover a row to see it on the device.', layout: 'Refresh to read the layouts on screen, then hover a row to see it on the device.', heat: 'Record, then use the app: each composable that recomposes is listed, the most often first, and the screen is coloured by it.', theme: 'Refresh to read the Material theme and the fonts on screen.' };
  function inspectReset() { inspect.windows = null; inspect.compose = null; inspect.theme = null; inspect.heat = null; inspect.nodes = []; inspect.sel = null; inspectPicking(false); highlight(null); heatDraw(); $('sim-inspect-node').hidden = true; $('sim-inspect-note').textContent = ''; $('sim-inspect-tree').innerHTML = '<p class="muted empty">' + INSPECT_EMPTY[inspect.mode] + '</p>'; $('sim-inspect-theme').innerHTML = '<p class="muted empty">' + INSPECT_EMPTY.theme + '</p>'; }
  function inspectPicking(on) {
    inspect.picking = on; $('sim-inspect-pick').checked = on;
    screens.forEach((s) => s.screen.classList.toggle('picking', on && s.device === inspect.device));
    if (!on) highlight(inspect.sel, true);
  }
  function inspectMode(mode) {
    if (mode === inspect.mode) return;
    inspect.mode = mode;
    $('sim-inspect-views').setAttribute('aria-pressed', String(mode === 'views'));
    $('sim-inspect-compose').setAttribute('aria-pressed', String(mode === 'compose'));
    $('sim-inspect-layout-mode').setAttribute('aria-pressed', String(mode === 'layout'));
    $('sim-inspect-heat-mode').setAttribute('aria-pressed', String(mode === 'heat'));
    $('sim-inspect-heat-bar').hidden = mode !== 'heat';
    $('sim-inspect-theme-mode').setAttribute('aria-pressed', String(mode === 'theme'));
    $('sim-inspect-compose-bar').hidden = mode !== 'compose';
    $('sim-inspect-tree').hidden = mode === 'theme';
    $('sim-inspect-theme').hidden = mode !== 'theme';
    $('sim-inspect-pick').parentElement.hidden = mode === 'theme';
    $('sim-inspect-tree').setAttribute('aria-label', { compose: 'Compose tree', layout: 'Layout tree', heat: 'Recompositions' }[mode] || 'View hierarchy');
    inspectReset(); inspectRefresh();
  }
  // A path of names and sibling places, which picks the same node again after a refresh.
  // Recompose's rows are sorted by a count that changes, so they are kept by their scope's id.
  function inspectPath(n, parent, i) { return n.key || (parent ? parent + '/' : '') + (n.name || n.cls || '?') + '#' + i; }
  async function inspectRefresh(args) {
    // One read at a time; one asked for meanwhile (a switch of tree, a count) runs after it.
    if (inspect.busy) { inspect.again = args || inspect.again || {}; return; }
    if (!session) return;
    inspect.device = inspect.device || $('sim-inspect-device').value || focused;
    $('sim-inspect-device').value = inspect.device;
    const mode = inspect.mode;
    inspect.busy = true;
    let r;
    const ask = INSPECT_KINDS[mode] ? Object.assign({ kind: INSPECT_KINDS[mode] }, args || {}) : args || {};
    try { r = await command(INSPECT_COMMANDS[mode], ask, inspect.device); } finally { inspect.busy = false; }
    if (inspect.again) { const next = inspect.again; inspect.again = null; inspectRefresh(next); if (mode !== inspect.mode || Object.keys(next).length) return; }
    if (mode !== inspect.mode) return;
    const tree = $(mode === 'theme' ? 'sim-inspect-theme' : 'sim-inspect-tree');
    if (!r || !r.ok || !r.result) { tree.innerHTML = ''; tree.appendChild(el('p', 'muted empty', 'Could not read the screen: ' + ((r && r.error) || 'no answer'))); return; }
    if (mode === 'theme') { inspect.theme = r.result; themeRender(); return; }
    if (mode === 'compose') { inspect.compose = r.result; inspectCountUi(); }
    else if (mode === 'layout') inspect.windows = layoutRoots(r.result);
    else if (mode === 'heat') { heatRead(r.result, ask); if (ask.record === true || ask.reset) { inspectRefresh(); return; } }
    else inspect.windows = Array.isArray(r.result.windows) ? r.result.windows : [];
    inspectRender();
  }
  // The tree as shown: in Compose, a library's composables are left out unless asked for, their
  // own under the composable that called them.
  function inspectShown() {
    if (inspect.mode !== 'compose') return inspect.windows;
    const keep = (n, parent, out) => {
      const kids = []; (n.children || []).forEach((c) => keep(c, parent, kids));
      if (n.lib && !inspect.lib && !n.view) { out.push(...kids); return; }
      out.push(Object.assign({}, n, { children: kids }));
    };
    const out = []; ((inspect.compose && inspect.compose.roots) || []).forEach((n) => keep(n, '', out));
    return out;
  }
  // `layout/inspector`'s trees, one per Compose root, as rows: bounds on screen (the payload's are
  // the root's own), named for the composable that wrote each layout.
  function layoutRoots(result) {
    const out = [];
    // Why there is nothing to show (no extractors, or one that failed), shown in place of the tree.
    inspect.problem = result.error ? 'The layout inspector could not load: ' + result.error
      : result.reason ? 'Layout needs compose-preview-daemon\'s extractors, which this simulator does not have (' + result.reason + ').' : null;
    (result.roots || []).forEach((root) => {
      const [ox, oy] = root.bounds || [0, 0];
      if (root.error && !root.payload) inspect.problem = 'A layout could not be read: ' + root.error;
      // The root layout is the Compose view's own: named for it.
      const node = (n, top) => {
        const b = n.bounds || {};
        return { name: n.displayName || (top ? root.name : n.component), component: n.component, source: n.source, size: n.size, tokens: n.tokens, modifiers: (n.modifiers || []).map((m) => m.name), bounds: [b.left + ox, b.top + oy, b.right + ox, b.bottom + oy], children: (n.children || []).map((c) => node(c, false)) };
      };
      if (root.payload && root.payload.root) out.push(node(root.payload.root, true));
    });
    return out;
  }
  // `compose/recomposition`'s counts, one row per composable that recomposed, the most often
  // first, with its bounds on screen (the payload's are its root's).
  function heatRead(result, ask) {
    const was = inspect.heat || {};
    const recording = ask.record != null ? ask.record && (result.roots || []).some((x) => x.recordingOn) : !!result.recordingOn;
    const h = { recording, problem: null, max: 0 };
    h.problem = result.error ? 'The recomposition counter could not load: ' + result.error
      : result.reason ? 'Recompose needs compose-preview-daemon\'s extractors, which this simulator does not have (' + result.reason + ').' : null;
    const nodes = [];
    (result.roots || []).forEach((root, r) => {
      const [ox, oy] = root.bounds || [0, 0];
      if (root.error) h.problem = (ask.record ? 'Recording could not start: ' : 'The counts could not be read: ') + root.error;
      ((root.payload && root.payload.nodes) || []).forEach((n) => {
        const b = n.bounds;
        nodes.push({ key: 'heat:' + r + ':' + n.nodeId, name: n.functionName || null, file: n.sourceFile, count: n.count, reason: n.reason, id: n.nodeId, bounds: b ? [b.x + ox, b.y + oy, b.x + ox + b.width, b.y + oy + b.height] : null });
      });
    });
    // A read just after Record started answers with no counts yet: keep what was shown.
    if (ask.record === true) { h.nodes = []; } else h.nodes = nodes.sort((a, b) => b.count - a.count || String(a.name).localeCompare(String(b.name)));
    if (ask.record === false) h.nodes = was.nodes || [];
    h.max = h.nodes.reduce((m, n) => Math.max(m, n.count), 0);
    inspect.heat = h;
    inspect.windows = h.nodes;
    $('sim-inspect-record').checked = recording;
    $('sim-inspect-heat-reset').disabled = !recording;
    $('sim-inspect-heat-note').textContent = recording ? 'Recording · ' + h.nodes.length + (h.nodes.length === 1 ? ' composable' : ' composables') : h.nodes.length ? 'Stopped' : '';
    clearInterval(inspect.heatPoll); inspect.heatPoll = 0;
    // While recording, the counts are read again every few seconds the tab is in view.
    if (recording) inspect.heatPoll = setInterval(() => {
      if (inspect.mode !== 'heat' || sideTab !== 'inspect' || $('sim-side').hidden || document.hidden || !session) return;
      inspectRefresh();
    }, 2000);
  }
  const REASONS = { STATE_READ: 'state it read changed', PARAMETER_CHANGE: 'its caller re-ran it', BOTH: 'state, and its caller', UNKNOWN: '' };
  // How hot a count is: yellow for the coolest, red for the most recomposed.
  function heatColor(count, alpha) {
    const t = inspect.heat && inspect.heat.max > 1 ? (count - 1) / (inspect.heat.max - 1) : 1;
    return 'hsla(' + Math.round(55 - 55 * t) + ',95%,50%,' + (alpha * (0.35 + 0.65 * t)).toFixed(2) + ')';
  }
  // The heat map on the device's screen: each recomposed composable's bounds, the hottest on top.
  function heatDraw() {
    screens.forEach((s) => s.screen.querySelectorAll('.heat').forEach((h) => h.remove()));
    const h = inspect.heat;
    const s = screens.get(inspect.device);
    if (inspect.mode !== 'heat' || !h || !s || !s.w || !$('sim-inspect-heat-show').checked) return;
    // In percent of the screen, so a resize (the window, the side panel) keeps them in place.
    const px = 100 / s.w, py = 100 / (s.h || s.w);
    const frag = document.createDocumentFragment();
    h.nodes.filter((n) => n.bounds).slice().reverse().forEach((n) => {
      const [l, t, r, b] = n.bounds;
      const box = el('div', 'heat');
      box.style.left = (l * px) + '%'; box.style.top = (t * py) + '%';
      box.style.width = ((r - l) * px) + '%'; box.style.height = ((b - t) * py) + '%';
      box.style.background = heatColor(n.count, 0.45);
      frag.append(box);
    });
    s.screen.appendChild(frag);
  }
  // A token's value as it reads: a colour's hex, a size, else its JSON.
  function tokenText(v) {
    if (v == null || typeof v !== 'object') return String(v);
    return Object.entries(v).map(([k, x]) => k + ' ' + (x != null && typeof x === 'object' ? JSON.stringify(x) : x)).join(' · ');
  }
  function inspectRender() {
    const tree = $('sim-inspect-tree');
    const was = inspect.sel && inspect.sel._path;
    if (inspect.mode === 'views' && inspect.windows === null) return;
    if (inspect.mode === 'compose') inspect.windows = inspectShown();
    const compose = inspect.mode === 'compose';
    const layout = inspect.mode === 'layout';
    const heat = inspect.mode === 'heat';
    const counting = compose && inspect.compose && inspect.compose.counting;
    inspect.nodes = []; inspect.sel = null;
    const frag = document.createDocumentFragment();
    let again = null;
    const walk = (n, depth, parent, at) => {
      const i = inspect.nodes.length; inspect.nodes.push(n); n._i = i; n._path = inspectPath(n, parent, at);
      if (n._path === was) again = n;
      const row = el('div', 'row' + (n.view ? ' host' : '')); row.setAttribute('role', 'treeitem'); row.dataset.i = String(i); row.style.paddingLeft = (8 + depth * 12) + 'px';
      if (compose) {
        row.append(el('span', 'cls', String(n.name || '?')));
        if (n.file) row.append(el('span', 'rid', n.file + (n.line ? ':' + n.line : '')));
        if (counting && n.count != null) { const c = el('span', 'cnt' + (n.count > 1 ? ' re' : ''), String(n.count)); c.title = n.count + (n.count === 1 ? ' composition' : ' compositions') + ' since counting began'; row.append(c); }
      } else if (heat) {
        row.append(el('span', 'cls', n.name || 'lambda'));
        if (n.file) row.append(el('span', 'rid', n.file));
        if (REASONS[n.reason]) row.append(el('span', 'why', REASONS[n.reason]));
        const c = el('span', 'cnt hot', String(n.count)); c.style.background = heatColor(n.count, 1); c.title = n.count + (n.count === 1 ? ' recomposition' : ' recompositions') + ' while recording';
        row.append(c);
      } else if (layout) {
        row.append(el('span', 'cls', String(n.name || '?')));
        if (n.size) row.append(el('span', 'rid', n.size.width + '×' + n.size.height));
        const bg = n.tokens && n.tokens.backgroundColor;
        if (bg) { const chip = el('span', 'chip'); chip.style.background = cssColor(bg); chip.title = 'background ' + bg; row.append(chip); }
      } else {
        row.append(el('span', 'cls', String(n.cls || '?').split('.').pop()));
        if (n.text) row.append(el('span', 'txt', '"' + String(n.text).slice(0, 40) + '"'));
        else if (n.desc) row.append(el('span', 'txt', '[' + String(n.desc).slice(0, 40) + ']'));
        if (n.resourceId) row.append(el('span', 'rid', '#' + String(n.resourceId).split('/').pop()));
      }
      frag.appendChild(row);
      (n.children || []).forEach((c, k) => walk(c, depth + 1, n._path, k));
    };
    (inspect.windows || []).forEach((w, k) => walk(w, 0, '', k));
    const top = tree.scrollTop;
    tree.replaceChildren(frag);
    tree.scrollTop = top;
    if (!inspect.nodes.length) {
      const h = inspect.heat || {};
      tree.appendChild(el('p', 'muted empty', compose ? 'No composables are on screen.' : layout ? inspect.problem || 'No Compose layouts are on screen.' : heat ? h.problem || (h.recording ? 'Recording: use the app, and what recomposes is listed here.' : INSPECT_EMPTY.heat) : 'Nothing is on screen.'));
    } else if ((layout && inspect.problem) || (heat && inspect.heat && inspect.heat.problem)) {
      tree.prepend(el('p', 'muted note', layout ? inspect.problem : inspect.heat.problem));
    }
    heatDraw();
    if (again) selectNode(again, true); else { $('sim-inspect-node').hidden = true; highlight(null); }
  }
  // ---- Theme: compose/theme's tokens and fonts/used's fonts, as a designer reads them -----------
  const SYSTEMS = { material3: 'Material 3', material: 'Material', 'wear-material3': 'Wear Material 3', 'wear-material': 'Wear Material' };
  // `#AARRGGBB` as CSS (`#RRGGBBAA`).
  function cssColor(argb) { const h = String(argb || '').replace('#', ''); return h.length === 8 ? '#' + h.slice(2) + h.slice(0, 2) : '#' + h; }
  // A role as words: onPrimaryContainer → on primary container.
  function roleWords(name) { return String(name).replace(/([A-Z])/g, ' $1').toLowerCase(); }
  function fontWeight(w) { const m = /(\d+)/.exec(String(w || '')); return m ? +m[1] : 400; }
  function unit(v, u) { return v == null ? null : (Math.round(v * 100) / 100) + (u === 'Em' ? ' em' : ' sp'); }
  // A shape's corners from its description (`RoundedCornerShape(topStart = CornerSize(size = 12.0.dp), …)`).
  function corners(desc) {
    const sizes = []; const re = /size = ([0-9.]+)\.dp|([0-9.]+)%|CornerSize\(size = ([0-9.]+)px/g; let m;
    while ((m = re.exec(desc))) sizes.push(m[1] != null ? m[1] + ' dp' : m[2] != null ? m[2] + '%' : m[3] + ' px');
    return sizes;
  }
  function themeRender() {
    const box = $('sim-inspect-theme');
    $('sim-inspect-node').hidden = true;
    const t = inspect.theme || {};
    const themes = t.themes || [];
    const fonts = (t.fonts && t.fonts.fonts) || [];
    const frag = document.createDocumentFragment();
    const section = (title, cls) => { const s = el('section', 'theme-part' + (cls ? ' ' + cls : '')); s.append(el('h4', null, title)); frag.append(s); return s; };
    if (!themes.length) frag.append(el('p', 'muted empty', 'No Material theme is on screen: a MaterialTheme from Material 3, Material or Wear provides one.'));
    themes.forEach((th, i) => {
      const tok = th.resolvedTokens || {};
      const head = el('div', 'theme-head'); head.dataset.theme = String(i);
      head.append(el('strong', null, (SYSTEMS[th.system] || th.system) + ' theme'), el('span', 'muted', (themes.length > 1 ? (i + 1) + ' of ' + themes.length + ' · ' : '') + th.nodes + (th.nodes === 1 ? ' layout' : ' layouts')));
      head.title = 'Hover to see where it applies';
      frag.append(head);
      const colors = Object.entries(tok.colorScheme || {});
      if (colors.length) {
        const s = section('Colours · ' + colors.length); const grid = el('div', 'swatches'); grid.dataset.theme = String(i);
        colors.forEach(([name, hex]) => {
          const sw = el('div', 'swatch'); sw.title = name + ' ' + hex;
          const chip = el('span', 'chip'); chip.style.background = cssColor(hex);
          sw.append(chip, el('span', 'name', roleWords(name)), el('code', null, hex));
          grid.append(sw);
        });
        s.append(grid);
      }
      const type = Object.entries(tok.typography || {});
      if (type.length) {
        const s = section('Typography · ' + type.length); s.dataset.theme = String(i);
        type.forEach(([name, st]) => {
          const row = el('div', 'type-row');
          const sample = el('span', 'sample', roleWords(name).replace(/^./, (c) => c.toUpperCase()));
          if (st.fontSize != null) sample.style.fontSize = Math.min(st.fontSize, 40) * (st.fontSizeUnit === 'Em' ? 14 : 1) + 'px';
          sample.style.fontWeight = String(fontWeight(st.fontWeight));
          if (/Italic/.test(st.fontStyle || '')) sample.style.fontStyle = 'italic';
          if (/Serif\b/.test(st.fontFamily || '') && !/SansSerif/.test(st.fontFamily)) sample.style.fontFamily = 'serif';
          else if (/Monospace/.test(st.fontFamily || '')) sample.style.fontFamily = 'monospace';
          const spec = [unit(st.fontSize, st.fontSizeUnit), st.lineHeight != null ? 'line ' + unit(st.lineHeight, st.lineHeightUnit) : null, String(fontWeight(st.fontWeight)), st.letterSpacing ? 'tracking ' + unit(st.letterSpacing, st.letterSpacingUnit) : null, st.fontFamily && st.fontFamily !== 'FontFamily.Default' ? String(st.fontFamily).replace('FontFamily.', '') : null].filter(Boolean).join(' · ');
          row.title = name;
          row.append(sample, el('span', 'spec muted', spec));
          s.append(row);
        });
      }
      const shapes = Object.entries(tok.shapes || {});
      if (shapes.length) {
        const s = section('Shapes · ' + shapes.length); const grid = el('div', 'shapes'); grid.dataset.theme = String(i);
        shapes.forEach(([name, desc]) => {
          const c = corners(desc); const same = c.length && c.every((x) => x === c[0]);
          const sh = el('div', 'shape'); sh.title = desc;
          const tile = el('span', 'tile');
          if (/Cut/.test(desc)) tile.classList.add('cut');
          if (c.length === 4) tile.style.borderRadius = c.map((x) => /%$/.test(x) ? x : (parseFloat(x) / 2).toFixed(1) + 'px').join(' ');
          sh.append(tile, el('span', 'name', roleWords(name)), el('code', null, same ? c[0] : c.length ? c.join(' ') : desc.replace(/\(.*$/, '')));
          grid.append(sh);
        });
        s.append(grid);
      }
    });
    const f = section(fonts.length ? 'Fonts in use · ' + fonts.length : 'Fonts in use', 'fonts');
    if (!fonts.length) f.append(el('p', 'muted', 'No Compose text is on screen.'));
    fonts.forEach((x) => {
      const row = el('div', 'font-row');
      const name = el('div', 'family');
      name.append(el('strong', null, x.requestedFamily), el('span', 'muted', ' ' + x.weight + (x.style === 'italic' ? ' italic' : '')));
      if (x.resolvedFamily && x.resolvedFamily !== x.requestedFamily) name.append(el('span', 'muted', ' → ' + x.resolvedFamily));
      const sample = el('div', 'sample', (x.samples || []).join(' · '));
      sample.style.fontWeight = String(x.weight); if (x.style === 'italic') sample.style.fontStyle = 'italic';
      const meta = [x.uses + (x.uses === 1 ? ' text' : ' texts'), x.sourceFile, x.fellBackFrom && x.fellBackFrom.length ? 'falls back from ' + x.fellBackFrom.join(', ') : null].filter(Boolean).join(' · ');
      row.append(name, sample, el('div', 'muted meta', meta));
      f.append(row);
    });
    if (t.truncated) frag.append(el('p', 'muted', 'Only the first layouts were read.'));
    const top = box.scrollTop;
    box.replaceChildren(frag);
    box.scrollTop = top;
  }
  function inspectCountUi() {
    const c = inspect.compose || {};
    $('sim-inspect-count').checked = !!c.counting;
    $('sim-inspect-note').textContent = c.truncated ? 'Only the first composables are shown.' : c.named === false && (c.roots || []).length ? 'Names come from Compose 1.10 or later; counting names the rest as they compose.' : '';
    clearInterval(inspect.poll); inspect.poll = 0;
    // While counting, the counts are read again every few seconds the tab is in view.
    if (c.counting) inspect.poll = setInterval(() => {
      if (inspect.mode !== 'compose' || sideTab !== 'inspect' || $('sim-side').hidden || document.hidden || !session) return;
      inspectRefresh();
    }, 3000);
  }
  function highlight(node, sel) {
    screens.forEach((s) => s.screen.querySelectorAll('.hl').forEach((h) => h.remove()));
    const s = screens.get(inspect.device);
    if (!node || !s || !Array.isArray(node.bounds) || !s.w) return;
    // Each axis on its own, as a touch is mapped (wireInput): the screen is drawn at the size its
    // box has, which a layout can squeeze on one axis before the next size() runs.
    const kx = s.screen.clientWidth / s.w, ky = s.screen.clientHeight / (s.h || s.w);
    const [l, t, r, b] = node.bounds;
    const box = el('div', 'hl' + (sel ? ' sel' : ''));
    box.style.left = (l * kx) + 'px'; box.style.top = (t * ky) + 'px';
    box.style.width = Math.max(1, (r - l) * kx) + 'px'; box.style.height = Math.max(1, (b - t) * ky) + 'px';
    s.screen.appendChild(box);
  }
  function selectNode(node, keepScroll) {
    if (inspect.mode === 'theme') return;
    inspect.sel = node;
    const tree = $('sim-inspect-tree');
    tree.querySelectorAll('.row.sel').forEach((r) => r.classList.remove('sel'));
    const dl = $('sim-inspect-node'); dl.innerHTML = ''; dl.hidden = !node;
    highlight(node, true);
    if (!node) return;
    const row = tree.querySelector('.row[data-i="' + node._i + '"]');
    if (row) { row.classList.add('sel'); if (!keepScroll) row.scrollIntoView({ block: 'nearest' }); }
    const add = (k, v) => { if (v == null || v === '') return; dl.append(el('dt', null, k), el('dd', null, String(v))); };
    if (inspect.mode === 'compose') {
      add('Composable', node.name); add('Package', node.package); add('Source', node.file ? node.file + (node.line ? ':' + node.line : '') : null);
      if (node.count != null && inspect.compose && inspect.compose.counting) add('Compositions', node.count + ' since counting began' + (node.count > 1 ? ' (' + (node.count - 1) + ' after the first)' : ''));
    } else if (inspect.mode === 'heat') {
      add('Composable', node.name || 'A composable lambda'); add('Source', node.file);
      add('Recompositions', node.count + ' while recording');
      add('Why', { STATE_READ: 'A state it read changed', PARAMETER_CHANGE: 'Its caller recomposed and called it again, with new arguments', BOTH: 'A state it read changed, and its caller called it again' }[node.reason]);
    } else if (inspect.mode === 'layout') {
      add('Composable', node.name); add('Layout', node.component !== node.name ? node.component : null); add('Source', node.source);
      if (node.size) add('Size', node.size.width + '×' + node.size.height + ' px');
      if (node.modifiers && node.modifiers.length) add('Modifiers', node.modifiers.join(', '));
      // The box a node paints is its bounds, shown already.
      Object.entries(node.tokens || {}).filter(([k]) => k !== 'paintBox').forEach(([k, v]) => add(roleWords(k).replace(/^./, (c) => c.toUpperCase()), tokenText(v)));
    } else {
      add('Class', node.cls); add('Text', node.text); add('Description', node.desc); add('Resource id', node.resourceId);
      add('Hint', node.hint); add('State', node.state);
    }
    if (Array.isArray(node.bounds)) { const [l, t, r, b] = node.bounds; add('Bounds', '[' + l + ',' + t + '][' + r + ',' + b + '] · ' + (r - l) + '×' + (b - t) + ' px'); }
    if (node.flags && node.flags.length) add('Flags', node.flags.join(', '));
  }
  function nodeAt(pt) {
    let best = null;
    const inside = (n) => Array.isArray(n.bounds) && pt.x >= n.bounds[0] && pt.x < n.bounds[2] && pt.y >= n.bounds[1] && pt.y < n.bounds[3];
    const walk = (n) => { if (!inside(n)) return; best = n; (n.children || []).forEach(walk); };
    // Recompose's rows are a flat list: the smallest composable under the point is the one meant.
    if (inspect.mode === 'heat') {
      const area = (n) => (n.bounds[2] - n.bounds[0]) * (n.bounds[3] - n.bounds[1]);
      (inspect.windows || []).forEach((n) => { if (inside(n) && (!best || area(n) < area(best))) best = n; });
      return best;
    }
    (inspect.windows || []).forEach(walk);
    return best;
  }
  async function inspectPick(s, pt, commit) {
    if (!inspect.windows) { if (!commit) return; await inspectRefresh(); }
    const node = nodeAt(pt);
    if (commit) { selectNode(node); inspectPicking(false); } else highlight(node, false);
  }
  async function inspectAt(device, pt) {
    inspect.device = device; $('sim-inspect-device').value = device;
    openTab('inspect');
    if (inspect.mode === 'theme') inspectMode('views');
    await inspectRefresh();
    selectNode(nodeAt(pt));
  }
  const tree = $('sim-inspect-tree');
  tree.addEventListener('mouseover', (e) => { const r = e.target.closest('.row'); if (r) highlight(inspect.nodes[+r.dataset.i], false); });
  tree.addEventListener('mouseleave', () => highlight(inspect.sel, true));
  tree.addEventListener('click', (e) => { const r = e.target.closest('.row'); if (r) selectNode(inspect.nodes[+r.dataset.i]); });
  $('sim-inspect-refresh').onclick = inspectRefresh;
  $('sim-inspect-pick').onchange = (e) => { inspect.device = $('sim-inspect-device').value; inspectPicking(e.target.checked); if (e.target.checked && !inspect.windows) inspectRefresh(); };
  $('sim-inspect-device').onchange = (e) => { inspect.device = e.target.value; inspectReset(); inspectRefresh(); };
  $('sim-inspect-views').onclick = () => inspectMode('views');
  $('sim-inspect-compose').onclick = () => inspectMode('compose');
  $('sim-inspect-layout-mode').onclick = () => inspectMode('layout');
  $('sim-inspect-theme-mode').onclick = () => inspectMode('theme');
  $('sim-inspect-heat-mode').onclick = () => inspectMode('heat');
  $('sim-inspect-record').onchange = (e) => inspectRefresh({ record: e.target.checked });
  $('sim-inspect-heat-reset').onclick = () => inspectRefresh({ reset: true });
  $('sim-inspect-heat-show').onchange = heatDraw;
  const themeBox = $('sim-inspect-theme');
  themeBox.addEventListener('mouseover', (e) => { const t = e.target.closest('[data-theme]'); highlight(t ? ((inspect.theme && inspect.theme.themes) || [])[+t.dataset.theme] : null, false); });
  themeBox.addEventListener('mouseleave', () => highlight(null));
  $('sim-inspect-count').onchange = (e) => inspectRefresh({ count: e.target.checked });
  $('sim-inspect-lib').onchange = (e) => { inspect.lib = e.target.checked; inspectRender(); };

  // ---- App: the app's lifecycle and the device's state, as an operator tests them ----------------
  const appDevice = () => $('sim-app-device').value || focused;
  // The network section shows the picked device's: a watch has its own three radios.
  let appNetwork = null;
  $('sim-app-device').addEventListener('change', () => { if (appNetwork) appNetwork(); });
  function networkTools(m, s, { row, out, btn, run }) {
    const body = el('div'); s.appendChild(body); const o = out(s);
    const press = (b, on) => b.setAttribute('aria-pressed', String(!!on));
    const group = (parent, label) => { const seg = el('span', 'seg'); seg.setAttribute('role', 'group'); seg.setAttribute('aria-label', label); parent.appendChild(seg); return seg; };
    return () => {
      const device = appDevice();
      body.innerHTML = ''; o.hidden = true;
      s.hidden = !takes(m, 'network', device);
      if (s.hidden) return;
      let state = {}; const shown = [];
      const show = (res) => { if (res && res.ok && res.result) { state = res.result; shown.forEach((f) => f()); } };
      const set = async (args, done) => show(await run(o, 'network', args, done));
      const toggle = (parent, label, key) => {
        const b = btn(parent, label, () => set({ [key]: !state[key] }, label + (state[key] ? ' off' : ' on')));
        shown.push(() => press(b, state[key])); press(b, false);
      };
      const choice = (parent, label, options, value, args) => {
        const seg = group(parent, label);
        options.forEach(([v, text]) => { const b = btn(seg, text, () => set(args(v), label + ': ' + text)); shown.push(() => press(b, value() === v)); press(b, false); });
      };
      const r = row(body);
      if (device === 'watch') {
        body.insertBefore(el('p', 'note', 'Automatic picks as Wear OS does: Bluetooth through the phone, then Wi‑Fi, then LTE.'), r);
        choice(r, 'Network', [['wear', 'Automatic'], ['offline', 'Offline']], () => state.mode, (mode) => ({ mode }));
        const line = row(body); line.appendChild(el('span', 'note', 'Radios:')); const radios = group(line, 'Radios');
        toggle(radios, 'Bluetooth', 'bluetooth'); toggle(radios, 'Wi‑Fi', 'wifi'); toggle(radios, 'Airplane mode', 'airplane');
        const lte = row(body); lte.appendChild(el('span', 'note', 'LTE:'));
        choice(lte, 'LTE', [['none', 'None'], ['off', 'Off'], ['auto', 'Automatic'], ['on', 'On']], () => state.mobile, (mobile) => (state.mode === 'wear' ? { mobile } : { mode: 'wear', mobile }));
        const more = group(row(body), 'Options'); toggle(more, 'Wi‑Fi first when charging', 'wifiWhenCharging'); toggle(more, 'Metered', 'metered');
        const now = el('p', 'note'); body.appendChild(now);
        const names = { bluetooth: 'Bluetooth, through the phone', wifi: 'Wi‑Fi', cellular: 'LTE' };
        shown.push(() => { now.textContent = 'Connected by: ' + (state.default ? names[state.default] || state.default : 'nothing'); });
      } else {
        choice(r, 'Network', [['wifi', 'Wi‑Fi'], ['cellular', 'Cellular'], ['offline', 'Offline']], () => state.mode, (mode) => ({ mode }));
        const more = group(r, 'Options'); toggle(more, 'Airplane mode', 'airplane'); toggle(more, 'Metered', 'metered');
      }
      if (device) command('network', {}, device).then((res) => { if (device === appDevice()) show(res); });
    };
  }
  function renderAppTools(m) {
    const c = new Set(m.commands || []);
    const root = $('sim-app'); root.innerHTML = '';
    const section = (title, note) => { const s = el('section'); s.appendChild(el('h3', null, title)); if (note) s.appendChild(el('p', 'note', note)); root.appendChild(s); return s; };
    const row = (parent) => { const r = el('div', 'row2'); parent.appendChild(r); return r; };
    const out = (parent) => { const o = el('pre', 'result'); o.hidden = true; parent.appendChild(o); return o; };
    const btn = (parent, label, fn, cls) => { const b = el('button', cls || null, label); b.type = 'button'; b.onclick = fn; parent.appendChild(b); return b; };
    const run = async (o, cmd, args, done) => {
      const r = await command(cmd, args, appDevice());
      o.hidden = false;
      o.textContent = r && r.ok ? (done || 'Done') + (r.result && typeof r.result === 'object' && Object.keys(r.result).length ? '\n' + JSON.stringify(r.result).slice(0, 400) : '') : 'Refused: ' + ((r && r.error) || 'no answer');
      nudge();
      return r;
    };
    if (c.has('startActivity')) {
      const s = section('Open a link', 'A deep link or URL, as an ACTION_VIEW intent.');
      const r = row(s); const input = el('input'); input.type = 'url'; input.placeholder = 'myapp://screen/42 or https://…'; input.setAttribute('aria-label', 'Link to open'); r.appendChild(input);
      const o = out(s);
      const go = () => { const v = input.value.trim(); if (v) run(o, 'startActivity', { intent: { action: 'android.intent.action.VIEW', data: v } }, 'Opened ' + v); };
      btn(r, 'Open', go, 'primary'); input.addEventListener('keydown', (e) => { if (e.key === 'Enter') go(); });
    }
    const life = ['launch', 'recreate', 'kill', 'forceStop', 'clearData'].filter((x) => c.has(x));
    if (life.length) {
      const s = section('Lifecycle', 'Process death keeps saved state (rememberSaveable, SavedStateHandle) and restores the task, as Android does.');
      const r = row(s); const o = out(s);
      if (c.has('launch')) btn(r, 'Relaunch', () => run(o, 'launch', {}, 'Relaunched'));
      if (c.has('recreate')) btn(r, 'Recreate activity', () => run(o, 'recreate', {}, 'Recreated (as for a configuration change)'));
      if (c.has('kill')) btn(r, 'Process death', () => run(o, 'kill', {}, 'Killed and restored'));
      if (c.has('forceStop')) btn(r, 'Force stop', () => run(o, 'forceStop', {}, 'Stopped'));
      if (c.has('clearData')) {
        const b = btn(r, 'Clear data…', () => {
          if (b.dataset.armed) { delete b.dataset.armed; b.textContent = 'Clear data…'; run(o, 'clearData', {}, 'Data cleared'); return; }
          b.dataset.armed = '1'; b.textContent = 'Click again to clear'; setTimeout(() => { delete b.dataset.armed; b.textContent = 'Clear data…'; }, 3000);
        }, 'danger');
      }
    }
    if (c.has('permissions')) {
      const s = section('Permissions');
      const r = row(s);
      const seg = el('span', 'seg'); seg.setAttribute('role', 'group'); seg.setAttribute('aria-label', 'When the app asks'); r.appendChild(el('span', 'note', 'When asked:')); r.appendChild(seg);
      const list = el('div'); s.appendChild(list); const o = out(s);
      const show = (res) => {
        list.innerHTML = '';
        if (!res) return;
        seg.querySelectorAll('button').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.p === res.policy)));
        (res.pending || []).forEach((p) => {
          const line = el('div', 'perm'); line.append(el('code', null, 'Asking: ' + (p.ask || []).map((n) => String(n).split('.').pop()).join(', ')));
          btn(line, 'Allow', () => apply({ answer: 'grant', requestId: p.requestId })); btn(line, 'Deny', () => apply({ answer: 'deny', requestId: p.requestId }));
          list.appendChild(line);
        });
        const st = res.state || {};
        if (!Object.keys(st).length) list.appendChild(el('p', 'note', 'The app declares no runtime permissions.'));
        for (const [name, v] of Object.entries(st)) {
          const line = el('div', 'perm'); line.append(el('code', null, name.replace('android.permission.', '')), el('span', 'st ' + v, v));
          btn(line, v === 'granted' ? 'Revoke' : 'Grant', () => apply(v === 'granted' ? { deny: [name] } : { grant: [name] }));
          list.appendChild(line);
        }
      };
      const apply = async (args) => { const res = await run(o, 'permissions', args, 'Updated'); if (res && res.ok) { o.hidden = true; show(res.result); } };
      [['ask', 'Ask'], ['grant', 'Allow all'], ['deny', 'Deny all']].forEach(([p, label]) => { const b = btn(seg, label, () => apply({ policy: p })); b.dataset.p = p; b.setAttribute('aria-pressed', 'false'); });
      btn(r, 'Refresh', () => apply({}));
      s.addEventListener('toggle', () => {});
      list.appendChild(el('p', 'note', 'Refresh to read what the app has been granted.'));
    }
    if (c.has('network')) { appNetwork = networkTools(m, section('Network'), { row, out, btn, run }); appNetwork(); } else appNetwork = null;
    if (c.has('qualifiers') || c.has('timezone')) {
      const s = section('Language and region');
      const chips = (values, onPick, label) => { const r = row(s); r.setAttribute('aria-label', label); values.forEach(([v, text]) => btn(r, text, () => onPick(v))); return r; };
      const field = (placeholder, label, onSet) => { const r = row(s); const input = el('input'); input.type = 'text'; input.placeholder = placeholder; input.setAttribute('aria-label', label); r.appendChild(input); const go = () => { const v = input.value.trim(); if (v) onSet(v); }; btn(r, 'Set', go); input.addEventListener('keydown', (e) => { if (e.key === 'Enter') go(); }); };
      const o = el('pre', 'result'); o.hidden = true;
      if (c.has('qualifiers')) {
        const locale = (v) => run(o, 'qualifiers', { value: v }, 'Locale ' + v);
        chips([['en-rUS', 'English (US)'], ['fr-rFR', 'Français'], ['de-rDE', 'Deutsch'], ['ja-rJP', '日本語'], ['ar', 'العربية (RTL)']], locale, 'Locales');
        field('Resource qualifiers, e.g. es-rMX or ldrtl', 'Locale or qualifiers', locale);
      }
      if (c.has('timezone')) {
        const zone = (v) => run(o, 'timezone', { value: v }, 'Time zone ' + v);
        chips([['UTC', 'UTC'], ['America/Los_Angeles', 'Los Angeles'], ['Europe/London', 'London'], ['Asia/Kolkata', 'Kolkata'], ['Asia/Tokyo', 'Tokyo']], zone, 'Time zones');
        field('Time zone, e.g. Australia/Sydney', 'Time zone', zone);
      }
      s.appendChild(o);
    }
    if (c.has('clipboard')) {
      const s = section('Clipboard', 'Put text on the device\'s clipboard, for the app to paste.');
      const r = row(s); const input = el('input'); input.type = 'text'; input.placeholder = 'Text for the device\'s clipboard'; input.setAttribute('aria-label', 'Clipboard text'); r.appendChild(input);
      const o = out(s);
      btn(r, 'Set', () => run(o, 'clipboard', { text: input.value }, 'Clipboard set'));
      if (navigator.clipboard && navigator.clipboard.readText) btn(r, 'From mine', async () => { try { input.value = await navigator.clipboard.readText(); } catch (_) { toast('The browser did not let the page read your clipboard.'); } });
      btn(r, 'Clear', () => run(o, 'clipboard', { clear: true }, 'Clipboard cleared'));
    }
    if (c.has('notifications')) {
      const s = section('Notifications'); const r = row(s); const o = out(s);
      btn(r, 'Open the shade', () => { shade.set(appDevice(), true); run(o, 'notifications', { op: 'open' }, 'Shade open'); });
      btn(r, 'Close the shade', () => { shade.set(appDevice(), false); run(o, 'notifications', { op: 'close' }, 'Shade closed'); });
    }
  }

  // ---- every action, for the palette and the shortcuts sheet -------------------------------------
  function globalActions() {
    const on = !!session;
    const list = [
      { group: 'Session', label: 'Command palette', keys: 'Mod+KeyK', run: openPalette, always: true },
      { group: 'Session', label: 'Keyboard shortcuts', keys: 'Mod+Slash', run: openKeys, always: true },
      on && { group: 'Capture', label: 'Save screenshot', keys: 'Alt+KeyS', run: () => screenshot() },
      on && { group: 'Capture', label: 'Copy screenshot', keys: 'Alt+KeyC', run: () => copyScreenshot() },
      on && { group: 'Capture', label: 'Save as Remote Compose', run: () => saveRc() },
      on && { group: 'Capture', label: recorder ? 'Stop recording video' : 'Record video', keys: 'Alt+KeyV', run: () => (recorder ? stopRecording() : startRecording()) },
      on && $('sim-record-scenario') && { group: 'Capture', label: scenarioRecording ? 'Stop recording scenario' : 'Record scenario', run: toggleScenarioRecording },
      on && { group: 'View', label: $('sim-side').hidden ? 'Show tools panel' : 'Hide tools panel', keys: 'Alt+KeyB', run: () => setSideClosed(!$('sim-side').hidden) },
      on && !tabButton('controls').hidden && { group: 'View', label: 'Controls', keys: 'Alt+Digit1', run: () => openTab('controls') },
      on && !tabButton('logcat').hidden && { group: 'View', label: 'Logcat', keys: 'Alt+KeyL', run: () => openTab('logcat') },
      on && !tabButton('inspect').hidden && { group: 'View', label: 'Inspect the screen', keys: 'Alt+KeyI', run: () => { inspect.device = focused; openTab('inspect'); inspectRefresh(); } },
      on && !tabButton('app').hidden && { group: 'View', label: 'App and device tools', keys: 'Alt+KeyA', run: () => openTab('app') },
      on && tabButton('events') && { group: 'View', label: 'Events', run: () => openTab('events') },
      !$('sim-full').hidden && { group: 'View', label: 'Full screen', run: enterFull },
      on && { group: 'Session', label: audioEnabled ? 'Mute sound' : 'Unmute sound', keys: 'Alt+KeyM', run: toggleAudio },
      on && !cfg.embed && { group: 'Session', label: 'Share with an agent…', run: openShare },
      on && !cfg.embed && { group: 'Session', label: 'Continue on desktop…', keys: 'Alt+KeyD', run: openHandoff },
      on && { group: 'Session', label: 'End session', run: stop },
      !on && !$('sim-start').disabled && { group: 'Session', label: 'Start', run: () => startDevices(available.filter((d) => plan.get(d).shown && plan.get(d).state === 'idle')) },
    ];
    return list.filter(Boolean);
  }
  function deviceEntries(device) {
    if (!device || !screens.has(device)) return [];
    const group = NAMES[device] || device;
    const st = disp.get(device) || {};
    const list = actionsOf(device).map((a) => ({ group, label: a.label, keys: a.keys, run: () => a.run(device) }));
    const theme = themeItem(device);
    if (theme) list.push({ group, label: st.night ? 'Light theme' : 'Dark theme', keys: theme.keys, run: theme.run });
    if (allowedNow().has('fontScale')) for (const [v, label] of FONT_SCALES[device === 'watch' ? 'watch' : 'phone']) list.push({ group, label: 'Font size: ' + label, run: () => displaySet(device, 'fontScale', { value: v }) });
    return list;
  }
  function allEntries() {
    const list = globalActions().concat(deviceEntries(focused));
    // Every other device's actions too, named for it, in the palette.
    screens.forEach((s) => { if (s.device !== focused && !s.side) deviceEntries(s.device).forEach((e) => list.push(Object.assign({}, e, { keys: null }))); });
    if (session && !tabButton('app').hidden) {
      const c = allowedNow();
      [['launch', 'Relaunch the app'], ['recreate', 'Recreate the activity'], ['kill', 'Process death (restore saved state)'], ['forceStop', 'Force stop']].forEach(([cmd, label]) => {
        if (c.has(cmd)) list.push({ group: 'App', label, run: () => command(cmd, {}, focused).then((r) => { toast(r && r.ok ? label + ': done' : 'Refused: ' + ((r && r.error) || 'no answer')); nudge(); }) });
      });
      if (c.has('startActivity')) list.push({ group: 'App', label: 'Open a link…', run: () => { openTab('app'); $('sim-app').querySelector('input[type=url]')?.focus(); } });
      if (c.has('permissions')) list.push({ group: 'App', label: 'Permissions…', run: () => openTab('app') });
      if (c.has('qualifiers')) list.push({ group: 'App', label: 'Language and region…', run: () => openTab('app') });
      if (c.has('network')) list.push({ group: 'App', label: 'Network…', run: () => openTab('app') });
    }
    return list;
  }

  // ---- the command palette -----------------------------------------------------------------------
  const palette = $('sim-palette'), pInput = $('sim-palette-input'), pList = $('sim-palette-list');
  let pItems = [], pSel = 0;
  function renderPalette() {
    const q = pInput.value.trim().toLowerCase().split(/\s+/).filter(Boolean);
    pItems = allEntries().filter((e) => { const t = (e.group + ' ' + e.label).toLowerCase(); return q.every((w) => t.includes(w)); });
    pSel = Math.min(pSel, Math.max(0, pItems.length - 1));
    pList.innerHTML = '';
    if (!pItems.length) { pList.appendChild(el('li', 'none', 'No matching command')); return; }
    pItems.forEach((e, i) => {
      const li = el('li'); li.setAttribute('role', 'option'); li.setAttribute('aria-selected', String(i === pSel));
      li.append(el('span', 'grp', e.group), el('span', null, e.label));
      if (e.keys) { const k = el('kbd', 'hint', keyLabel(e.keys)); li.appendChild(k); }
      li.onmousemove = () => { if (pSel !== i) { pSel = i; renderPalette(); } };
      li.onclick = () => runPalette(i);
      pList.appendChild(li);
    });
    pList.children[pSel]?.scrollIntoView({ block: 'nearest' });
  }
  function runPalette(i) { const e = pItems[i]; palette.close(); if (e) e.run(); }
  function openPalette() {
    closeMenus(); if (palette.open) return;
    pInput.value = ''; pSel = 0; renderPalette();
    if (palette.showModal) palette.showModal(); else palette.setAttribute('open', '');
    pInput.focus();
  }
  pInput.addEventListener('input', () => { pSel = 0; renderPalette(); });
  pInput.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowDown') { e.preventDefault(); pSel = Math.min(pItems.length - 1, pSel + 1); renderPalette(); }
    else if (e.key === 'ArrowUp') { e.preventDefault(); pSel = Math.max(0, pSel - 1); renderPalette(); }
    else if (e.key === 'Enter') { e.preventDefault(); runPalette(pSel); }
  });
  palette.addEventListener('close', () => focusedScreen()?.wrap.focus());
  palette.addEventListener('click', (e) => { if (e.target === palette) palette.close(); });

  // ---- the shortcuts sheet -----------------------------------------------------------------------
  function openKeys() {
    closeMenus();
    const body = $('sim-keys-body'); body.innerHTML = '';
    const table = (title, rows) => {
      body.appendChild(el('h3', null, title));
      const t = el('table'); rows.forEach(([k, v]) => { const tr = el('tr'); const a = el('td'); a.appendChild(el('kbd', null, k)); tr.append(a, el('td', null, v)); t.appendChild(tr); }); body.appendChild(t);
    };
    table('On a device\'s screen', [
      ['Click', 'Tap'], ['Drag', 'Swipe'], ['Press and hold', 'Long press'], ['Right-click', 'The screen\'s menu: inspect, paste, screenshot, device buttons'],
      ['Wheel', 'Scroll (a watch: turn the crown)'],
      ['Trackpad, two fingers', 'Swipe, with the app\'s own fling'], ['Trackpad pinch', 'Pinch to zoom at the pointer (with a mouse, Ctrl and the wheel)'],
      [keyLabel('Alt') + ' and drag', 'Two fingers, mirrored: pinch and turn. Hold Shift too to move both'], ['Typing', 'Types into the focused field'], ['Esc', 'Back'],
    ]);
    const seen = new Set(); const rows = [];
    allEntries().forEach((e) => { if (!e.keys || seen.has(e.keys)) return; seen.add(e.keys); rows.push([keyLabel(e.keys), (e.group === 'Session' || e.group === 'Capture' || e.group === 'View' ? '' : e.group + ': ') + e.label]); });
    table('Shortcuts' + (focused ? ' (for the ' + (NAMES[focused] || focused).toLowerCase() + ')' : ''), rows);
    const d = $('sim-keys'); if (d.showModal) d.showModal(); else d.setAttribute('open', '');
  }

  // ---- the keyboard: the palette, the sheet, and each action's shortcut --------------------------
  const codeOf = (e) => [(e.metaKey || e.ctrlKey) ? 'Mod' : null, e.altKey ? 'Alt' : null, e.shiftKey && (e.metaKey || e.ctrlKey || e.altKey) ? 'Shift' : null, e.code].filter(Boolean).join('+');
  document.addEventListener('keydown', (e) => {
    if (e.defaultPrevented || palette.open || $('sim-keys').open) return;
    const combo = codeOf(e);
    const inField = e.target.closest && e.target.closest('input, textarea, select, [contenteditable]');
    if (combo === 'Mod+KeyK') { e.preventDefault(); openPalette(); return; }
    if (combo === 'Mod+Slash' || (e.key === '?' && !inField && !(e.target.closest && e.target.closest('.device.live')))) { e.preventDefault(); openKeys(); return; }
    if (e.key === 'Escape' && !menuEl.hidden) { closeMenus(); return; }
    if (!e.altKey || inField) return;
    const hit = globalActions().concat(deviceEntries(focused)).find((a) => a.keys === combo);
    if (hit) { e.preventDefault(); hit.run(); }
  });
  $('sim-more').onclick = () => {
    const items = globalActions().filter((a) => a.group !== 'Capture' && a.label !== 'End session' && !/sound$/.test(a.label)).map((a) => ({ label: a.label, hint: a.keys, run: a.run }));
    openMenu($('sim-more'), items);
  };

  // ---- Sharing the session with an agent ---------------------------------------------------------
  // The person makes a link (POST …/agent) and gives it to an agent, which then drives this same
  // session while they carry on; it works until they stop sharing or the session ends. The server
  // says who is here (`agents`) and what each agent does (`input` events), shown where it did it.
  const sharing = { shared: false, agents: [] };
  function agentRequest(method) {
    return fetch(cfg.api + '/sessions/' + encodeURIComponent(session.sessionId) + '/agent', {
      method, credentials: 'same-origin', headers: { 'X-Simulator-Session-Secret': session.secret },
    });
  }
  async function openShare() {
    closeMenus();
    if (!session || cfg.embed) return;
    const body = $('sim-share-body'); body.innerHTML = '';
    body.appendChild(el('p', null, 'Making the link…'));
    if (!$('sim-share').open) $('sim-share').showModal();
    let r = null, res = {};
    try { r = await agentRequest('POST'); res = await r.json().catch(() => ({})); } catch (_) { res = { reason: 'Could not reach the server.' }; }
    body.innerHTML = '';
    if (!r || !r.ok) { body.appendChild(el('p', 'error', res.reason || 'Could not share the session.')); return; }
    const link = location.origin + res.path;
    body.appendChild(el('p', 'muted', 'Give this link to your agent. It drives this same session, and you can both use it at once.'));
    const code = el('code', 'cmd', link); code.id = 'sim-share-link'; body.appendChild(code);
    const row = el('div', 'row2');
    const copy = el('button', 'primary', 'Copy for an agent'); copy.type = 'button';
    copy.onclick = async () => {
      const text = 'Join the Android simulator session I have open, and drive it with me: ' + link
        + '\nUse simulator_attach with that link if you have the android-simulator tools; otherwise read ' + location.origin + '/agent';
      try { await navigator.clipboard.writeText(text); toast('Copied. Paste it to your agent'); } catch (_) { toast('The browser did not let the page copy; select the link instead.'); }
    };
    const stopIt = el('button', null, 'Stop sharing'); stopIt.type = 'button';
    stopIt.onclick = async () => {
      let done = false;
      try { done = (await agentRequest('DELETE')).ok; } catch (_) {}
      if (!done) { toast('Could not stop sharing: the server did not answer.'); return; }
      $('sim-share').close(); toast('Stopped sharing; the link no longer works');
    };
    row.append(copy, stopIt); body.appendChild(row);
    const who = el('p', 'share-who'); who.id = 'sim-share-who'; who.setAttribute('role', 'status'); body.appendChild(who);
    body.appendChild(el('p', 'muted small', 'Anyone with the link can see the screen and control the app' + (res.logs ? ', and read its log,' : '')
      + ' until you stop sharing or the session ends. They cannot end the session or let the app reach new hosts.'));
    agentsShown();
    copy.focus();
  }
  function agentsHere(m) {
    const was = sharing.agents;
    sharing.shared = !!m.shared; sharing.agents = Array.isArray(m.agents) ? m.agents.map(String) : [];
    const came = sharing.agents.filter((a) => !was.includes(a)), left = was.filter((a) => !sharing.agents.includes(a));
    if (came.length) toast(came.join(', ') + ' joined this session');
    else if (left.length && sharing.shared) toast(left.join(', ') + ' left');
    agentsShown();
  }
  function agentsShown() {
    const n = sharing.agents.length, b = $('sim-agent'), who = $('sim-agent-who');
    b.classList.toggle('on', n > 0);
    who.hidden = !n; who.textContent = n === 1 ? sharing.agents[0] : n + ' agents';
    b.title = n ? sharing.agents.join(', ') + (n === 1 ? ' is' : ' are') + ' in this session' : 'Share this session with an agent, which drives it with you';
    b.setAttribute('aria-label', n ? b.title : 'Share with an agent');
    const line = $('sim-share-who');
    if (line) line.textContent = n ? 'Here now: ' + sharing.agents.join(', ') : 'Waiting for an agent to join…';
  }
  function sharingReset() {
    sharing.shared = false; sharing.agents = []; agentsShown(); $('sim-agent').hidden = true;
    if ($('sim-share').open) $('sim-share').close();
  }
  // An agent's input, where it landed: a ring for a tap, a line for a swipe, else a caption.
  function agentInput(device, e) {
    if (e.by !== 'agent') return;
    const s = screens.get(screenKey(device, e.display)) || screens.get(screenKey(device));
    if (!s || !s.screen || !s.w || !s.h) return;
    const pct = (x, y) => [100 * Number(x) / s.w, 100 * Number(y) / s.h];
    const name = e.name || 'Agent';
    let mark, at = null;
    if (e.cmd === 'swipe' && e.x1 != null && e.x2 != null) {
      const [x1, y1] = pct(e.x1, e.y1), [x2, y2] = pct(e.x2, e.y2);
      const NS = 'http://www.w3.org/2000/svg';
      mark = document.createElementNS(NS, 'svg'); mark.setAttribute('class', 'agent-mark swipe');
      const line = document.createElementNS(NS, 'line');
      line.setAttribute('x1', x1 + '%'); line.setAttribute('y1', y1 + '%'); line.setAttribute('x2', x2 + '%'); line.setAttribute('y2', y2 + '%');
      mark.appendChild(line); at = [x2, y2];
    } else if ((e.cmd === 'tap' || e.cmd === 'longPress') && e.x != null && e.y != null) {
      at = pct(e.x, e.y); mark = el('div', 'agent-mark tap'); mark.style.left = at[0] + '%'; mark.style.top = at[1] + '%';
    }
    const what = e.cmd === 'text' ? 'typed' : e.cmd === 'key' ? 'pressed ' + [].concat(e.key).join(' ') : at ? '' : e.cmd;
    const label = el('div', 'agent-mark label' + (at ? '' : ' low'), name + (what ? ': ' + what : ''));
    if (at) { label.style.left = Math.min(80, Math.max(20, at[0])) + '%'; label.style.top = Math.min(92, at[1]) + '%'; }
    s.screen.querySelectorAll('.agent-mark').forEach((o) => o.remove());
    const marks = mark ? [mark, label] : [label];
    marks.forEach((o) => { o.setAttribute('aria-hidden', 'true'); s.screen.appendChild(o); });
    setTimeout(() => marks.forEach((o) => o.remove()), 1600);
  }
  $('sim-agent').onclick = openShare;

  // ---- Moving to and from the desktop app -------------------------------------------------------
  // "Continue on desktop" makes a one-time code (POST …/handoff) and opens the desktop app with
  // android-simulator://handoff?server=…&code=…: `stream` shows this same session there (it keeps
  // running here), `resume` packs the app's data, screen and display settings for it to run
  // locally. The desktop comes back here with ?attach=<code> (its streamed session) or
  // ?resume=<code> (a new session started from what it ran).
  const DESKTOP_APP = 'https://github.com/yschimke/android-simulator/releases/latest';
  let resumeCode = null;
  // Whether this visitor may download the app's APKs (the server's `downloadable`): running it on
  // their own computer needs them.
  let appDownloadable = false;
  function openHandoff() {
    closeMenus();
    if (!session || cfg.embed) return;
    const body = $('sim-handoff-body'); body.innerHTML = '';
    body.appendChild(el('p', 'muted', 'Carry on in the Android Simulator desktop app: a window of its own, with the device\'s buttons, menus and docked tools.'));
    const row = el('div', 'choices');
    const choice = (kind, title, text) => {
      const b = el('button', 'choice'); b.type = 'button';
      b.append(el('strong', null, title), el('span', null, text));
      b.onclick = () => handoff(kind);
      row.appendChild(b);
      return b;
    };
    choice('stream', 'Stream it to the desktop', 'The app keeps running on the server; the desktop window shows it and takes your input. Nothing is copied.').classList.add('recommended');
    const local = choice('resume', 'Run it on this computer', 'Saves the app\'s data, its screen and its display settings, and resumes it on your machine: no network lag, and it keeps going offline.');
    // A PR build's APKs stay on the server, as do an app's that its operator does not let you
    // download: those can only be streamed.
    if (String(cfg.appId).startsWith('build:') || !appDownloadable) {
      local.disabled = true;
      local.querySelector('span').textContent = String(cfg.appId).startsWith('build:')
        ? 'Not for a PR build: its APKs stay on the server. Stream it instead.'
        : 'This app\'s operator keeps it on the server. Stream it instead.';
    }
    body.appendChild(row);
    const note = el('p', 'muted small', 'Needs the desktop app. ');
    const a = el('a', null, 'Get it'); a.href = DESKTOP_APP; a.target = '_blank'; a.rel = 'noopener';
    note.appendChild(a);
    body.appendChild(note);
    $('sim-handoff').showModal();
    row.querySelector('button').focus();
  }
  async function handoff(kind) {
    const body = $('sim-handoff-body');
    body.innerHTML = '';
    body.appendChild(el('p', null, kind === 'resume' ? 'Saving the app\'s state…' : 'Preparing the session for the desktop…'));
    let r = null, res = {};
    try {
      r = await fetch(cfg.api + '/sessions/' + encodeURIComponent(session.sessionId) + '/handoff', {
        method: 'POST', credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json', 'X-Simulator-Session-Secret': session.secret },
        body: JSON.stringify({ kind }),
      });
      res = await r.json().catch(() => ({}));
    } catch (_) { res = { reason: 'Could not reach the server.' }; }
    body.innerHTML = '';
    if (!r || !r.ok) { body.appendChild(el('p', 'error', res.reason || 'Could not hand the session over.')); return; }
    const link = 'android-simulator://handoff?server=' + encodeURIComponent(location.origin) + '&code=' + encodeURIComponent(res.code);
    const open = () => { const a = document.createElement('a'); a.href = link; a.rel = 'noopener'; document.body.appendChild(a); a.click(); a.remove(); };
    body.appendChild(el('p', null, kind === 'resume'
      ? 'Opening the desktop app, which downloads the app and resumes it where you left it.'
      : 'Opening the desktop app on this session. It stays open here too.'));
    const again = el('button', 'primary', 'Open the desktop app'); again.type = 'button'; again.onclick = open;
    const actions = el('div', 'row2'); actions.appendChild(again);
    if (kind === 'resume') {
      const end = el('button', null, 'End the session here'); end.type = 'button';
      end.onclick = () => { $('sim-handoff').close(); stop(); };
      actions.appendChild(end);
    }
    body.appendChild(actions);
    const help = el('details', 'handoff-help');
    help.appendChild(el('summary', null, 'Nothing opened?'));
    const p = el('p', 'muted small', 'Install the desktop app (');
    const get = el('a', null, 'download'); get.href = DESKTOP_APP; get.target = '_blank'; get.rel = 'noopener';
    p.append(get, document.createTextNode('), or run this in a terminal within five minutes:'));
    const cmd = 'android-simulator remote handoff \'' + link + '\'';
    const pre = el('code', 'cmd', cmd);
    const copy = el('button', null, 'Copy'); copy.type = 'button';
    copy.onclick = () => navigator.clipboard && navigator.clipboard.writeText(cmd).then(() => toast('Copied the command'));
    help.append(p, pre, copy);
    body.appendChild(help);
    open();
  }
  $('sim-desktop').onclick = openHandoff;

  // Arriving from the desktop app: its streamed session (?attach=) or its state (?resume=).
  async function fromDesktop() {
    const attach = params.get('attach'), resume = params.get('resume');
    if (cfg.embed || (!attach && !resume)) return false;
    params.delete('attach'); params.delete('resume');
    history.replaceState(null, '', location.pathname + (params.toString() ? '?' + params : '') + location.hash);
    if (resume) { resumeCode = resume; start(); return true; }
    let r, res = {};
    try {
      r = await fetch(cfg.api + '/handoffs/' + encodeURIComponent(attach), { method: 'POST', credentials: 'same-origin' });
      res = await r.json().catch(() => ({}));
    } catch (_) { say('Could not reach the server.'); return false; }
    if (!r.ok || !res.session || res.session.appId !== cfg.appId) { say(res.reason || 'That link from the desktop has expired; open it again from the desktop app.'); return false; }
    rememberLaunch(res.session);
    attachSession(res.session);
    toast('Continuing the session from your desktop');
    return true;
  }

  // `?run=1` (the index's launch buttons) starts the app once discovered, unless a session is being
  // resumed. It is dropped from the address first, so a reload after the session ends does not
  // start another.
  (async () => {
    await discover();
    const resumed = (await fromDesktop()) || (await resumeLaunch());
    if (params.get('run') !== '1' || cfg.embed) return;
    params.delete('run');
    history.replaceState(null, '', location.pathname + (params.toString() ? '?' + params : '') + location.hash);
    if (!resumed) start();
  })();
  toParent('ready', { appId: cfg.appId, modes: cfg.modes });
})();
