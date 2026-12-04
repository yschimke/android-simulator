package ee.schimke.composeai.simulator.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A whole document around [body]: the simulator's pages carry no site chrome, so they embed. */
internal fun simulatorPlainPage(title: String, body: String): String =
  """<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${html(title)}</title>
<style>$SIMULATOR_CSS</style>
</head><body>$body</body></html>"""

/**
 * The viewer, for this server's page and for an embed alike. Its config names the app, whether it
 * is an embed, and the origins its parent may be ([allowedParents]): the only windows it talks to
 * with `postMessage`. Everything the app is, it learns from its start request, which is authorized.
 * On this server's page, [signInPath] is where a start refused for want of sign-in points the
 * visitor, back to this page.
 */
internal fun simulatorViewerBody(
  appId: String,
  embed: Boolean,
  allowedParents: List<String>,
  label: String? = null,
  modes: List<String> = emptyList(),
  signInPath: String? = null,
  versions: List<String> = emptyList(),
  startPath: String? = null,
  banner: String? = null,
  /** The API levels a device may run here, the default first ([SimulatorRuntime.sdks]). */
  sdks: List<Int> = emptyList(),
): String {
  val config = buildJsonObject {
    put("sdks", JsonArray(sdks.map(::JsonPrimitive)))
    put(
      "profiles",
      JsonArray(
        SimulatorDeviceProfile.ALL.map {
          buildJsonObject {
            put("id", it.id)
            put("device", it.device.id)
            put("label", it.label)
            put("w", it.widthDp)
            put("h", it.heightDp)
            put("round", it.round)
          }
        },
      ),
    )
    put("appId", appId)
    put("embed", embed)
    put("parents", JsonArray(allowedParents.map(::JsonPrimitive)))
    label?.let { put("label", it) }
    put("modes", JsonArray(modes.map(::JsonPrimitive)))
    put("versions", JsonArray(versions.map(::JsonPrimitive)))
    put("api", SIMULATOR_API)
    put("adminHeader", SIMULATOR_ADMIN_HEADER)
    startPath?.let { put("startPath", it) }
    signInPath?.takeUnless { embed }?.let { put("signIn", it) }
  }
    .toString()
  // Inside <script>: never let a value close the element.
  .replace("<", "\\u003c")
  val home = if (embed) "" else """<a class="muted" href="/">All apps</a>"""
  val bannerHtml = banner?.let { """<p class="message muted">${html(it)}</p>""" }.orEmpty()
  return """
<main class="sim ${if (embed) "embed" else "page"}">
  <header class="bar">
    $home<strong id="sim-title">${html(label ?: appId)}</strong>
    <span id="sim-mode-wrap" hidden><select id="sim-mode" aria-label="Device"></select></span>
    <span id="sim-version-wrap" hidden><select id="sim-version" aria-label="Version"></select></span>
    <button id="sim-start" type="button" hidden>Start</button>
    <button id="sim-full" type="button" hidden title="Run the phone full screen, at this screen's own size">Full screen</button>
    <button id="sim-audio" class="audio-btn" type="button" hidden aria-pressed="false" aria-label="Unmute sound" title="Sound muted — click to unmute"><svg class="ico ico-off" viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 5.8H5l3.5-3v10.4L5 10.2H2.5a.7.7 0 0 1-.7-.7v-3a.7.7 0 0 1 .7-.7Z" fill="currentColor"/><path d="m11 6 3 4m0-4-3 4" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"/></svg><svg class="ico ico-on" viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 5.8H5l3.5-3v10.4L5 10.2H2.5a.7.7 0 0 1-.7-.7v-3a.7.7 0 0 1 .7-.7Z" fill="currentColor"/><path d="M10.8 5.4a3.6 3.6 0 0 1 0 5.2m2-7.2a6.4 6.4 0 0 1 0 9.2" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/></svg><span class="eq" aria-hidden="true"><i></i><i></i><i></i></span></button>
    <span id="sim-tools" class="tools" hidden>
      <button id="sim-shot" type="button" title="Save the screen as a PNG">Screenshot</button>
      <button id="sim-record" type="button" aria-pressed="false" title="Record the screen as a video">Record</button>
      <span id="sim-display" class="display" hidden>
        <label>Theme <select id="sim-theme"><option value="no">Light</option><option value="yes">Dark</option></select></label>
        <label><span id="sim-font-label">Font</span> <select id="sim-font"><option value="0.85">Small</option><option value="1">Default</option><option value="1.15">Large</option><option value="1.3">Larger</option><option value="1.5">Huge</option><option value="2">Largest</option></select></label>
        <label><span id="sim-watch-font-label">Font</span> <select id="sim-watch-font"><option value="0.94">0.94×</option><option value="1">Default</option><option value="1.06">1.06×</option><option value="1.12">1.12×</option><option value="1.18">1.18×</option><option value="1.24">1.24×</option></select></label>
      </span>
    </span>
    <button id="sim-stop" type="button" hidden>End</button>
    <span id="sim-remaining" class="muted"></span>
  </header>
  $bannerHtml
  <section id="sim-stage" class="stage" hidden>
    <div class="label" id="sim-stage-label">Starting</div>
    <progress id="sim-progress" max="4" value="0"></progress>
    <div class="muted" id="sim-stage-elapsed"></div>
  </section>
  <section id="sim-devices" class="devices" aria-live="polite"></section>
  <div id="sim-fs-nav" class="fs-nav" role="toolbar" aria-label="Full screen" hidden><button type="button" data-k="back" title="Back" aria-label="Back">◁</button><button type="button" data-k="home" title="Home" aria-label="Home">○</button><button type="button" data-k="exit" title="Leave full screen" aria-label="Leave full screen">✕</button></div>
  <section id="sim-add" class="add-devices" aria-label="Add a device" hidden></section>
  <section id="sim-controls" class="controls" aria-label="Device controls" hidden></section>
  <p id="sim-message" class="message" role="status" hidden></p>
  <details id="sim-log-wrap" class="log"${if (embed) " hidden" else ""}><summary>Events</summary><ol id="sim-log"></ol></details>
</main>
<script type="application/json" id="sim-config">$config</script>
<script>$SIMULATOR_JS</script>"""
}

/** Shown on `/b/{id}` for a build whose tombstone is still kept after expiry. */
internal fun simulatorBuildExpiredBody(build: SimulatorBuildRecord): String {
  val expiredAt =
    build.expiredAtEpochMillis?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "earlier"
  return """
<main class="sim page">
  <header class="bar"><a class="muted" href="/">All apps</a><strong>${html(build.label())}</strong></header>
  <p class="message">This build expired at ${html(expiredAt)} (${html(build.expiredReason ?: "expired")}). Ask a maintainer to publish again.</p>
</main>"""
}

/**
 * The index: who is signed in and the apps they could start ([apps]; null while the simulator is
 * off), each linked to its page. Signed out, it offers [signIn] instead.
 */
internal fun simulatorIndexBody(
  viewer: String?,
  apps: List<SimulatorAppSummaryV1>?,
  signIn: SimulatorSignIn?,
  builds: List<SimulatorBuildRecord> = emptyList(),
  /** When each app's startup screens were taken, by app id and then device id. */
  shots: Map<String, Map<String, Long>> = emptyMap(),
  /** The viewer's limits when they are signed in as a guest; null for a member or nobody. */
  guest: SimulatorGuestPolicy? = null,
): String {
  val guestNote =
    guest?.let {
      """<p class="message">You are signed in as a guest: a session lasts up to """ +
        """${it.sessionMinutes} minutes, one at a time, and at most ${it.maxUsers} guests """ +
        """use the simulator at once. Guest sessions end first when it is busy.</p>"""
    } ?: ""
  val account =
    when {
      viewer != null && signIn != null ->
        """<span class="muted">Signed in as ${html(viewer)}</span>""" +
          """<button id="sim-signout" type="button">Sign out</button>"""
      viewer != null -> """<span class="muted">Signed in as ${html(viewer)}</span>"""
      signIn != null ->
        """<a class="button primary" href="${html(signIn.startPath)}?return=%2F">Sign in with GitHub</a>"""
      else -> ""
    }
  val list =
    when {
      apps == null -> """<p class="message">This server does not run the simulator.</p>"""
      apps.isNotEmpty() || builds.isNotEmpty() -> simulatorRepoGroups(apps, builds, shots)
      viewer == null && signIn != null ->
        """<p class="message">Sign in to see the apps you can run.</p>"""
      else -> """<p class="message">There are no apps you can run yet.</p>"""
    }
  // A JSON POST: this service refuses a form post that carries the session cookie.
  val signOut =
    if (viewer == null || signIn == null) ""
    else
      "<script>document.getElementById('sim-signout').addEventListener('click',()=>fetch(" +
        jsString(signIn.logoutPath + "?return=%2F") +
        ",{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/json'}," +
        "body:'{}'}).finally(()=>location.assign('/')));</script>"
  return """
<main class="sim page">
  <header class="bar"><strong>Android simulator</strong>$account</header>
  $guestNote$list
</main>$signOut"""
}

/**
 * [apps] and pull request [builds] grouped by GitHub repository, alphabetically, with apps of no
 * known repository last under "Other apps". The repositories flow as cards, each as wide as its
 * apps, so repositories of one app share a line. Each starts collapsed to one row of its apps'
 * startup screens ([shots]: when each device's was taken, by app id); expanding it shows each app's
 * launch buttons and details. Repositories and apps can be starred; the visitor's stars and which
 * repositories are open are kept in this browser (`localStorage`). Starred repositories go first,
 * and starred apps also appear in a "Favourite apps" card at the top. An expanded repository takes
 * a whole line.
 */
private fun simulatorRepoGroups(
  apps: List<SimulatorAppSummaryV1>,
  builds: List<SimulatorBuildRecord>,
  shots: Map<String, Map<String, Long>>,
): String {
  class Group(val name: String?) {
    val apps = mutableListOf<SimulatorAppSummaryV1>()
    val builds = mutableListOf<SimulatorBuildRecord>()
  }
  val groups = linkedMapOf<String, Group>()
  fun group(repository: String?): Group {
    val key = repository?.lowercase().orEmpty()
    return groups.getOrPut(key) { Group(repository) }
  }
  apps.forEach { group(it.repository).apps += it }
  builds.forEach { group(it.project).builds += it }
  val sorted = groups.entries.sortedWith(compareBy({ it.key.isEmpty() }, { it.key }))
  val sections =
    sorted.joinToString("") { (key, g) ->
      val count = g.apps.size + g.builds.size
      val countNote = if (count > 1) """ <span class="muted">$count apps</span>""" else ""
      val title =
        if (g.name == null) {
          """<span class="title"><span class="rname">Other apps</span>$countNote</span>"""
        } else {
          val owner = g.name.substringBefore('/', "")
          val repo = g.name.substringAfter('/')
          val ownerLine =
            if (owner.isEmpty()) "" else """<span class="owner">${html(owner)}/</span>"""
          """<span class="title"><a href="https://github.com/${html(g.name)}" title="${html(g.name)}">""" +
            """$ownerLine<span class="rname">${html(repo)}</span></a>$countNote</span>"""
        }
      val star =
        if (g.name == null) ""
        else
          """<button class="fav" type="button" aria-pressed="false" """ +
            """aria-label="Favourite ${html(g.name)}" title="Favourite">☆</button>"""
      val heading =
        """<h2>$star$title<button class="toggle" type="button" aria-expanded="false" """ +
          """aria-label="Details" title="Details">▾</button></h2>"""
      val tiles =
        g.apps.joinToString("") { simulatorAppTile(it, shots[it.appId].orEmpty()) } +
          g.builds.joinToString("", transform = ::simulatorBuildTile)
      val items =
        g.apps.joinToString("") { simulatorAppItem(it, shots[it.appId].orEmpty()) } +
          g.builds.joinToString("", transform = ::simulatorBuildItem)
      """<section class="repo" data-repo="${html(key)}">$heading""" +
        """<ul class="strip">$tiles</ul><ul class="apps" hidden>$items</ul></section>"""
    }
  val favourites =
    """<section class="repo favs" id="sim-fav-apps" hidden><h2><span class="star">★</span>""" +
      """<span class="title"><span class="rname">Favourite apps</span></span></h2><ul class="strip"></ul></section>"""
  return """<div id="sim-repos">$favourites$sections</div><script>$SIMULATOR_FAVOURITES_JS</script>"""
}

/**
 * An app's startup screen: the phone's, with the watch's beside it for an app with both, or a
 * placeholder shaped like its first device until a session has booted it.
 */
private fun simulatorThumb(app: SimulatorAppSummaryV1, taken: Map<String, Long>): String {
  fun img(device: String) =
    """<img class="shot $device" loading="lazy" alt="" """ +
      """src="/simulator/${html(app.appId)}/startup/$device.png?t=${taken.getValue(device)}">"""
  val devices = listOf("phone", "watch").filter { it in taken }
  val primaryDevice = if ("phone" in app.packages || "phone" in app.modes) "phone" else "watch"
  val inner =
    when {
      devices.isEmpty() ->
        """<span class="shot $primaryDevice none">${html(app.label.take(1).uppercase())}</span>"""
      else -> devices.joinToString("") { img(it) }
    }
  val kind = if (devices.size == 2) " pair" else ""
  return """<span class="thumb$kind" aria-hidden="true">$inner</span>"""
}

/** One app in a collapsed repository's row: its startup screen and name, linked to its page. */
private fun simulatorAppTile(app: SimulatorAppSummaryV1, taken: Map<String, Long>): String =
  """<li class="tile" data-app="${html(app.appId)}"><a href="/simulator/${html(app.appId)}" """ +
    """title="${html(app.description ?: app.label)}">${simulatorThumb(app, taken)}""" +
    """<span class="tname">${html(app.label)}</span></a>${simulatorAppStar(app)}</li>"""

private fun simulatorBuildTile(build: SimulatorBuildRecord): String =
  """<li class="tile build"><a href="/b/${html(build.buildId)}" title="${html(build.label())}">""" +
    """<span class="thumb" aria-hidden="true"><span class="shot phone none">""" +
    """${build.pr?.let { "#$it" } ?: "PR"}</span></span>""" +
    """<span class="tname">${html(build.pr?.let { "PR #$it" } ?: build.label())}</span></a></li>"""

private fun simulatorAppStar(app: SimulatorAppSummaryV1): String =
  """<button class="fav app-fav" type="button" aria-pressed="false" data-app="${html(app.appId)}" """ +
    """aria-label="Favourite ${html(app.label)}" title="Favourite">☆</button>"""

/**
 * One app in an expanded repository: its startup screen and name, an icon button per mode that
 * starts a session straight away, its description, and where it comes from.
 */
private fun simulatorAppItem(app: SimulatorAppSummaryV1, taken: Map<String, Long>): String {
  val path = "/simulator/${html(app.appId)}"
  val launch =
    app.modes.joinToString("", """<span class="launch">""", "</span>") { mode ->
      val name = SIMULATOR_MODE_BUTTONS[mode] ?: mode
      val icon = SIMULATOR_MODE_ICONS[mode]
      """<a class="button icon" href="$path?mode=${html(mode)}&amp;run=1" """ +
        """title="Run on ${html(name.lowercase())}" aria-label="Run ${html(app.label)} on """ +
        """${html(name.lowercase())}">${icon ?: html(name)}</a>"""
    }
  val description = app.description?.let { "<p>${html(it)}</p>" }.orEmpty()
  val repo = app.repository
  val details = buildList {
    if (repo != null) {
      add("Repository" to """<a href="https://github.com/${html(repo)}">${html(repo)}</a>""")
    }
    app.version?.let { v ->
      val tag =
        if (repo != null) {
          """<a href="https://github.com/${html(repo)}/releases/tag/${html(v)}">${html(v)}</a>"""
        } else html(v)
      val older = app.versions.size - 1
      add("Release" to tag + if (older > 0) """ <span class="muted">+$older older</span>""" else "")
    }
    add("Devices" to html(app.modes.joinToString(" · ")))
    if (app.packages.isNotEmpty()) {
      add(
        "Package" to
          app.packages.entries
            .distinctBy { it.value }
            .joinToString(", ") { (device, pkg) ->
              if (app.packages.size > 1 && app.packages.values.distinct().size > 1) {
                "<code>${html(pkg)}</code> <span class=\"muted\">(${html(device)})</span>"
              } else "<code>${html(pkg)}</code>"
            },
      )
    }
  }
  val dl =
    details.joinToString("", """<dl class="details">""", "</dl>") { (k, v) ->
      "<dt>${html(k)}</dt><dd>$v</dd>"
    }
  return """<li class="app" data-app="${html(app.appId)}"><a class="thumb-link" href="$path" """ +
    """tabindex="-1">${simulatorThumb(app, taken)}</a><div class="body"><div class="head">""" +
    """${simulatorAppStar(app)}<a href="$path"><strong>${html(app.label)}</strong></a>""" +
    """$launch</div>$description$dl</div></li>"""
}

/** One pull request build in an expanded repository: its page, its PR and commit, and expiry. */
private fun simulatorBuildItem(b: SimulatorBuildRecord): String {
  val expires = java.time.Instant.ofEpochMilli(b.expiresAtEpochMillis).toString()
  val project = html(b.project)
  val details = buildList {
    b.pr?.let {
      add("Pull request" to """<a href="https://github.com/$project/pull/$it">#$it</a>""")
    }
    b.headSha?.let {
      add(
        "Commit" to
          """<a href="https://github.com/$project/commit/${html(it)}"><code>${html(b.shortSha() ?: it)}</code></a>""",
      )
    }
    add("Devices" to html(b.modes.joinToString(" · ")))
    add("Published by" to "@${html(b.publisher)}")
    add("Expires" to html(expires))
  }
  val dl =
    details.joinToString("", """<dl class="details">""", "</dl>") { (k, v) ->
      "<dt>${html(k)}</dt><dd>$v</dd>"
    }
  return """<li class="app build"><a class="thumb-link" href="/b/${html(b.buildId)}" tabindex="-1">""" +
    """<span class="thumb" aria-hidden="true"><span class="shot phone none">PR</span></span></a>""" +
    """<div class="body"><div class="head"><a href="/b/${html(b.buildId)}"><strong>""" +
    """${html(b.label())}</strong></a><span class="muted">pull request build</span></div>$dl</div></li>"""
}

/**
 * The index's state in this browser, in `localStorage`, each a JSON array: `sim-favourites`, the
 * starred repositories (lower-case `owner/repo`), which go first in the order they were starred;
 * `sim-app-favourites`, the starred app ids, repeated in the "Favourite apps" row; and
 * `sim-expanded`, the repositories shown with their details.
 */
private const val SIMULATOR_FAVOURITES_JS =
  """
(() => {
  const root = document.getElementById('sim-repos');
  const favRow = document.getElementById('sim-fav-apps');
  const sections = Array.from(root.querySelectorAll('section.repo[data-repo]'));
  function load(key) {
    try { const v = JSON.parse(localStorage.getItem(key) || '[]'); return Array.isArray(v) ? v : []; }
    catch (_) { return []; }
  }
  function save(key, v) { try { localStorage.setItem(key, JSON.stringify(v)); } catch (_) {} }
  function toggle(list, item) { return list.includes(item) ? list.filter((x) => x !== item) : list.concat([item]); }
  let favs = load('sim-favourites'), appFavs = load('sim-app-favourites'), open = load('sim-expanded');
  function star(b, on) {
    b.setAttribute('aria-pressed', on ? 'true' : 'false'); b.textContent = on ? '★' : '☆';
    b.title = on ? 'Unfavourite' : 'Favourite';
  }
  function render() {
    sections.forEach((s) => {
      const b = s.querySelector('h2 button.fav'); if (b) star(b, favs.includes(s.dataset.repo));
      const expanded = open.includes(s.dataset.repo);
      s.classList.toggle('open', expanded);
      s.querySelector('ul.apps').hidden = !expanded;
      s.querySelector('ul.strip').hidden = expanded;
      const t = s.querySelector('button.toggle');
      t.setAttribute('aria-expanded', expanded ? 'true' : 'false');
      t.textContent = expanded ? '▴' : '▾';
      t.title = expanded ? 'Collapse' : 'Details'; t.setAttribute('aria-label', t.title);
    });
    root.querySelectorAll('button.app-fav').forEach((b) => star(b, appFavs.includes(b.dataset.app)));
    const rank = (s) => { const i = favs.indexOf(s.dataset.repo); return i < 0 ? favs.length + sections.indexOf(s) : i; };
    sections.slice().sort((a, b) => rank(a) - rank(b)).forEach((s) => root.appendChild(s));
    const row = favRow.querySelector('ul.strip');
    row.textContent = '';
    appFavs.forEach((id) => {
      const tile = root.querySelector('section.repo[data-repo] li.tile[data-app="' + CSS.escape(id) + '"]');
      if (!tile) return;
      const copy = tile.cloneNode(true);
      star(copy.querySelector('button.app-fav'), true);
      row.appendChild(copy);
    });
    favRow.hidden = !row.children.length;
  }
  root.addEventListener('click', (e) => {
    const t = e.target.closest('button.toggle');
    if (t) { open = toggle(open, t.closest('section.repo').dataset.repo); save('sim-expanded', open); render(); return; }
    const b = e.target.closest('button.fav'); if (!b) return;
    if (b.classList.contains('app-fav')) { appFavs = toggle(appFavs, b.dataset.app); save('sim-app-favourites', appFavs); }
    else { favs = toggle(favs, b.closest('section.repo').dataset.repo); save('sim-favourites', favs); }
    render();
  });
  render();
})();
"""

/** The launch button label for each device mode. */
private val SIMULATOR_MODE_BUTTONS =
  mapOf("phone" to "Phone", "watch" to "Watch", "paired" to "Paired")

/** The index's launch button icon for each device mode: a phone, a watch, and the two together. */
private val SIMULATOR_MODE_ICONS: Map<String, String> = run {
  fun phoneAt(x: Int) =
    """<rect x="$x" y="2" width="9" height="16" rx="2" fill="none" stroke="currentColor" stroke-width="1.6"/>""" +
      """<path d="M${x + 3} 15h3" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/>"""
  fun watchAt(cx: Int, r: Int) =
    """<path d="M${cx - 2} ${10 - r - 2.5}h4M${cx - 2} ${10 + r + 2.5}h4" stroke="currentColor" """ +
      """stroke-width="1.8" stroke-linecap="round"/>""" +
      """<circle cx="$cx" cy="10" r="$r" fill="none" stroke="currentColor" stroke-width="1.6"/>"""
  fun svg(body: String) =
    """<svg viewBox="0 0 20 20" width="18" height="18" aria-hidden="true">$body</svg>"""
  mapOf(
    "phone" to svg(phoneAt(5)),
    "watch" to svg(watchAt(10, 5)),
    "paired" to svg(phoneAt(1) + watchAt(15, 3)),
  )
}

/** [text] as a JavaScript string literal that cannot close its `<script>` element. */
private fun jsString(text: String): String = JsonPrimitive(text).toString().replace("<", "\\u003c")

private fun html(text: String): String =
  text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

private const val SIMULATOR_CSS =
  """
:root{color-scheme:light dark;--bg:#f6f7f9;--fg:#1b1d21;--muted:#646a73;--panel:#fff;--edge:#d5d9e0;--accent:#3567e8}
@media (prefers-color-scheme:dark){:root{--bg:#121417;--fg:#e8eaee;--muted:#9aa1ab;--panel:#1c1f24;--edge:#30353d;--accent:#7c9cff}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:14px/1.4 system-ui,sans-serif}
.sim{max-width:1100px;margin:0 auto;padding:12px 16px}.sim.embed{padding:8px}
.bar{display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-bottom:12px}
.bar strong{font-size:15px;margin-right:auto}
button,select{font:inherit;border:1px solid var(--edge);background:var(--panel);color:var(--fg);border-radius:8px;padding:6px 12px;cursor:pointer}
button:hover{border-color:var(--accent)}#sim-start{background:var(--accent);border-color:var(--accent);color:#fff}
.audio-btn{display:inline-flex;align-items:center;gap:5px;padding:5px 9px;color:var(--muted)}
.audio-btn[hidden]{display:none}
.audio-btn .ico{width:15px;height:15px;display:block;flex:none}
.audio-btn .ico-on{display:none}.audio-btn.on .ico-on{display:block}.audio-btn.on .ico-off{display:none}
.audio-btn.on{color:var(--accent);border-color:var(--accent)}
.audio-btn.sounding:not(.on){color:var(--fg)}
.audio-btn .eq{display:inline-flex;align-items:flex-end;gap:2px;height:12px;width:10px}
.audio-btn .eq i{display:block;width:2px;height:2px;border-radius:1px;background:currentColor;opacity:.3;transition:height .12s ease-out,opacity .18s ease}
.audio-btn.sounding .eq i{background:var(--accent);opacity:.72}
.audio-btn.on.sounding .eq i{opacity:.95}
@media (prefers-reduced-motion:reduce){.audio-btn .eq i{transition:none}}
.tools{display:inline-flex;gap:8px;align-items:center;flex-wrap:wrap}
.tools[hidden],.display[hidden]{display:none}
.display{display:inline-flex;gap:8px;align-items:center}
.display label{display:inline-flex;gap:4px;align-items:center;color:var(--muted);font-size:12px}
.display label[hidden]{display:none}
#sim-record.on{color:#fff;background:#d93025;border-color:#d93025}
.muted{color:var(--muted);font-size:12px}
.stage{background:var(--panel);border:1px solid var(--edge);border-radius:10px;padding:12px;margin-bottom:12px}
.stage progress{width:100%;height:8px}
.devices{display:flex;gap:24px;flex-wrap:wrap;justify-content:center;align-items:flex-start}
.device{display:flex;flex-direction:column;align-items:center;gap:8px;outline:none}
.screen{position:relative;background:#000;border:10px solid #23262b;border-radius:28px;overflow:hidden;touch-action:none;user-select:none}
.device.watch .screen{border-radius:50%;border-width:14px}
.device:focus-visible .screen{box-shadow:0 0 0 3px var(--accent)}
.screen canvas,.screen img{display:block;width:100%;height:100%;-webkit-user-drag:none;pointer-events:none}
.screen .wait{position:absolute;inset:0;display:grid;place-items:center;color:#aaa;font-size:12px}
.screen .wait[hidden],[hidden]{display:none}
.keys{display:flex;gap:6px;flex-wrap:wrap;justify-content:center}.keys button{padding:4px 10px}
.views{display:inline-flex;border:1px solid var(--edge);border-radius:8px;overflow:hidden}.views button{border:0;border-radius:0;padding:4px 12px}.views button.on{background:var(--edge);font-weight:600}
.name{font-size:12px;color:var(--muted);text-transform:capitalize}
.message{background:var(--panel);border:1px solid var(--edge);border-radius:10px;padding:10px 12px}
.devices.asleep .screen canvas,.devices.asleep .screen img{filter:grayscale(.7) brightness(.6)}
.devices.asleep::after{content:attr(data-label);position:absolute;left:50%;transform:translateX(-50%);margin-top:-28px;background:var(--panel);border:1px solid var(--edge);border-radius:999px;padding:6px 14px;font-size:13px}
.devices{position:relative}
.device.phone{order:1}.device.watch{order:2}
.device.watch .screen.square{border-radius:22px}
.device.pending .screen{border-color:#2d3138}
.device.pending .splash{position:absolute;inset:0;display:grid;place-items:center;font-size:56px;font-weight:600;color:#e8eaee;background:linear-gradient(160deg,#2b3a67,#121417)}
.device.pending .shot{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.device.pending .scrim{position:absolute;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:10px;padding:14px;background:rgba(10,12,16,.66);color:#fff;text-align:center;backdrop-filter:grayscale(.6)}
.device.pending .scrim .status{font-size:13px;max-width:92%;line-height:1.35}
.device.pending .scrim .elapsed{font-size:11px;opacity:.7}
.device.pending .scrim progress{width:70%;height:6px}
.device.pending .scrim button.go{background:var(--accent);border-color:var(--accent);color:#fff;font-weight:600;padding:8px 18px;border-radius:999px;font-size:15px}
.device.pending .scrim button.go::before{content:"▶ "}
.device .opts{display:flex;gap:6px;align-items:center;flex-wrap:wrap;justify-content:center;max-width:380px}
.device .opts select{font-size:12px;padding:4px 6px;max-width:240px}
.device .opts select:disabled{opacity:.6;cursor:default}
.device.pending{position:relative}
.device.pending .dismiss{position:absolute;top:-8px;right:-8px;width:28px;height:28px;padding:0;border-radius:50%;font-size:16px;line-height:1;color:var(--muted);z-index:1}
.add-devices{display:flex;gap:10px;justify-content:center;flex-wrap:wrap;margin-top:16px}
.add-devices select.add{border-style:dashed;color:var(--accent);max-width:320px}
.controls{columns:300px auto;column-gap:10px;margin-top:12px}
.controls details{background:var(--panel);border:1px solid var(--edge);border-radius:10px;padding:8px 12px;break-inside:avoid;margin:0 0 10px}
.controls details.active{border-color:var(--accent)}
.controls summary{cursor:pointer;display:flex;gap:8px;align-items:baseline}
.controls summary .badge{font-size:11px;color:var(--muted)}.controls details.active summary .badge{color:var(--accent)}
.controls .rc-stage{position:relative;margin-top:6px;--card-background-color:var(--panel);--primary-text-color:var(--fg);--secondary-text-color:var(--muted)}.controls canvas.rc{display:block;width:100%}
/* The player's input overlays scroll (overflow:auto); a slider's default margin made each one a few px too wide, so every row grew scrollbars. Fit the inputs and clip the rest. */
.controls .rc-stage>div{overflow:hidden!important}.controls .rc-stage input{box-sizing:border-box;max-width:100%}.controls .rc-stage input[type=range]{margin-left:0;margin-right:0}
.controls details.off{display:none}.controls details.idle summary>span.badge:first-of-type{display:none}
.controls summary .unpin{margin-left:auto;border:0;background:none;padding:0 4px;font-size:16px;line-height:1;color:var(--muted)}.controls summary .unpin:hover{color:var(--fg)}
/* An open panel's document draws its own title and in-use badge: the summary keeps only its disclosure arrow (and the device, with several). */
.controls details[open]>summary>strong,.controls details[open]>summary>span:first-of-type{display:none}
.controls .controls-bar{column-span:all;margin-bottom:10px;display:flex;gap:8px;align-items:center;font-size:12px;color:var(--muted)}
.controls .controls-bar select{font-size:12px;padding:3px 8px;border-style:dashed;color:var(--accent);max-width:100%}
.controls .row{display:grid;grid-template-columns:7.5em 1fr 6em;gap:6px;align-items:center;margin-top:6px}
.controls .row label{font-size:12px;color:var(--muted)}
.controls .row input[type=range]{width:100%}
.controls .row input[type=number],.controls .row input[type=text],.controls .row select{width:100%;font:inherit;padding:2px 4px;border:1px solid var(--edge);border-radius:6px;background:var(--bg);color:var(--fg)}
.controls .group{font-size:11px;text-transform:uppercase;letter-spacing:.04em;color:var(--muted);margin-top:8px}
.log ol{max-height:220px;overflow:auto;font:12px ui-monospace,monospace;padding-left:20px}
a{color:var(--accent)}
a.button{display:inline-block;text-decoration:none;border:1px solid var(--edge);background:var(--panel);color:var(--fg);border-radius:8px;padding:6px 12px}
a.button.primary{background:var(--accent);border-color:var(--accent);color:#fff}
/* The index flows: each repository is a card as wide as its row of apps (up to the page), so repositories of one app share a line; an open one takes a whole line. */
#sim-repos{display:flex;flex-wrap:wrap;gap:14px;align-items:flex-start}
.repo{flex:0 1 auto;min-width:0;max-width:100%;background:var(--panel);border:1px solid var(--edge);border-radius:12px;padding:8px 10px 4px}
.repo.open{flex-basis:100%;background:none;border-color:transparent;padding:0}
/* The heading never widens its card (width:0;min-width:100%): the row of apps sets the width, and a long name wraps. */
.repo h2{display:flex;align-items:flex-start;gap:6px;font-size:14px;margin:0 0 8px;width:0;min-width:100%}
.repo h2 .title{flex:1;min-width:0;line-height:1.25;overflow-wrap:anywhere}
.repo h2 .title a{color:var(--fg);text-decoration:none}.repo h2 .title a:hover{color:var(--accent)}
.repo h2 .title .muted{font-weight:400}
.repo h2 .owner{display:block;font-size:11px;font-weight:400;color:var(--muted)}
.repo h2 .toggle{flex:none;font-size:12px;line-height:1;padding:3px 7px;color:var(--muted)}
.repo h2 .star{color:#e8a400;font-size:18px;line-height:1}
.repo h2 button.fav{margin-top:1px}
button.fav{border:0;background:none;padding:0 2px;font-size:18px;line-height:1;color:var(--muted)}
button.fav[aria-pressed=true]{color:#e8a400}
.strip{list-style:none;margin:0;padding:2px 2px 6px;display:flex;gap:12px;overflow-x:auto}
.strip[hidden],.apps[hidden]{display:none}
.tile{position:relative;flex:none;width:176px}
.tile a{display:flex;flex-direction:column;align-items:center;gap:6px;text-decoration:none;color:var(--fg)}
.tile a:hover .thumb{outline:2px solid var(--accent);outline-offset:2px}
.tile .tname{font-size:12px;text-align:center;line-height:1.2;max-width:100%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.tile .app-fav{position:absolute;top:-4px;right:2px;font-size:16px;background:var(--panel);border-radius:50%;width:22px;height:22px;opacity:0;transition:opacity .15s}
.tile:hover .app-fav,.tile .app-fav:focus-visible,.tile .app-fav[aria-pressed=true]{opacity:1}
.thumb{position:relative;display:inline-flex;align-items:flex-end;border-radius:12px}
/* A shot keeps its own shape: the height is fixed and the width follows the image (9:16 until it loads, and for a placeholder), so the whole display shows. */
.thumb .shot{display:block;background:#000;border:3px solid #23262b;object-fit:contain}
.thumb .shot.phone{height:280px;width:auto;aspect-ratio:auto 9/16;border-radius:14px}
.thumb .shot.watch{width:150px;height:150px;border-radius:50%;margin:65px 0}
.thumb.pair .shot.watch{position:absolute;right:-16px;bottom:-6px;width:84px;height:84px;margin:0;border-width:2px}
.thumb .shot.none{display:grid;place-items:center;background:var(--bg);border:1px dashed var(--edge);color:var(--muted);font-size:22px;font-weight:600}
.apps{list-style:none;margin:0;padding:0;display:grid;gap:8px}
.apps li.app{background:var(--panel);border:1px solid var(--edge);border-radius:10px;padding:10px 12px;display:flex;gap:16px;align-items:flex-start}
.apps .thumb-link{flex:none;padding-right:6px}.apps .thumb .shot.phone{height:200px;border-radius:12px}
.apps .thumb .shot.watch{width:120px;height:120px;margin:0}.apps .thumb.pair .shot.watch{width:60px;height:60px}
.apps .body{flex:1;min-width:0;display:flex;flex-direction:column;gap:6px}
.apps .head{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.apps .head a{text-decoration:none;font-size:15px}.apps p{margin:0}
.apps .launch{display:flex;gap:6px;margin-left:auto}
a.button.icon{display:inline-grid;place-items:center;padding:5px 8px;color:var(--fg)}a.button.icon:hover{border-color:var(--accent);color:var(--accent)}
.details{display:grid;grid-template-columns:max-content 1fr;gap:2px 12px;margin:0;font-size:12px}
/* Full screen (body.fs): the phone alone, filling the screen without its bezel, and a small bar of back, home and leave. */
body.fs{overflow:hidden;background:#000}body.fs .sim{max-width:none;padding:0}
body.fs .sim>:not(#sim-devices):not(#sim-fs-nav):not(#sim-message){display:none!important}
/* A launch's error, or its sign-in link, stays readable over the full-screen phone. */
body.fs #sim-message:not([hidden]){position:fixed;z-index:12;left:12px;right:12px;top:max(12px,env(safe-area-inset-top))}
body.fs #sim-devices{position:fixed;inset:0;z-index:10;background:#000;display:grid;place-items:center;gap:0}
body.fs #sim-devices>.device:not(.phone){display:none}
body.fs .device.phone{gap:0}
body.fs .device.phone .keys,body.fs .device.phone .name,body.fs .device.phone .opts,body.fs .device.phone .dismiss{display:none}
body.fs .device.phone .screen{border:0;border-radius:0}
body.fs .device.pending.phone .screen{width:100vw!important;height:100vh!important;height:100dvh!important}
.fs-nav{position:fixed;z-index:11;left:50%;bottom:max(10px,env(safe-area-inset-bottom));transform:translateX(-50%);display:flex;gap:2px;padding:3px;border-radius:999px;background:rgba(20,22,26,.72);transition:opacity .4s}
.fs-nav[hidden]{display:none}.fs-nav.dim{opacity:.25}
.fs-nav button{background:none;border:0;color:#fff;font-size:16px;line-height:1;padding:7px 14px}
.details dt{color:var(--muted)}.details dd{margin:0;overflow-wrap:anywhere}.details code{font-size:11px}
"""

/**
 * The viewer's script. Vanilla and inline: the embed's CSP allows this origin's script only, and
 * nothing here needs a bundle. Two constants joined at run time ([SIMULATOR_JS_START], then
 * [SIMULATOR_JS_CONTROLS], one function's body split at a line): a class file holds a string
 * constant of at most 64 KiB, and the compiler folds constants joined with `+` back into one.
 */
private val SIMULATOR_JS: String =
  listOf(SIMULATOR_JS_START, SIMULATOR_JS_CONTROLS).joinToString("")

/** The viewer's script up to its control panels. */
private const val SIMULATOR_JS_START =
  """
(() => {
  const cfg = JSON.parse(document.getElementById('sim-config').textContent);
  const ${'$'} = (id) => document.getElementById(id);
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
    const btn = ${'$'}('sim-audio');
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
  const say = (text) => { const m = ${'$'}('sim-message'); m.textContent = text || ''; m.hidden = !text; };
  const log = (text) => {
    const li = document.createElement('li'); li.textContent = text;
    const ol = ${'$'}('sim-log'); ol.appendChild(li); while (ol.children.length > 80) ol.firstChild.remove();
  };

  function setModes(modes) {
    const sel = ${'$'}('sim-mode'); sel.innerHTML = '';
    const names = { phone: 'Phone', watch: 'Watch', paired: 'Phone + watch (paired)' };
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
  const NAMES = { phone: 'Phone', watch: 'Watch' };
  const ANDROID = { 33: '13', 34: '14', 35: '15', 36: '16', 37: '17' };
  let available = [], pairable = false, stageInfo = null, sessionDevices = null;
  // device -> { shown, profile, sdk, state: idle | queued | starting | running, initial, since, error }
  const plan = new Map();
  const cards = new Map();
  const profilesOf = (device) => PROFILES.filter((p) => p.device === device);
  const profileOf = (id) => PROFILES.find((p) => p.id === id);
  const sdkLabel = (l) => (ANDROID[l] ? 'Android ' + ANDROID[l] + ' (API ' + l + ')' : 'API ' + l);

  function initPlan(modes, wanted) {
    available = ['phone', 'watch'].filter((d) => modes.includes(d) || modes.includes('paired'));
    pairable = modes.includes('paired');
    const shown =
      wanted === 'paired' && pairable ? ['phone', 'watch']
        : wanted && available.includes(wanted) ? [wanted]
        : available.slice(0, 1);
    for (const d of available) {
      const p = plan.get(d) || { profile: (profilesOf(d)[0] || {}).id, sdk: SDKS[0], state: 'idle', error: null };
      p.shown = shown.includes(d);
      plan.set(d, p);
    }
    if (available.includes('phone') && coarse) fitProfile();
    ${'$'}('sim-full').hidden = !!cfg.embed || !available.includes('phone');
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
    const prof = profileOf(p.profile) || { w: device === 'watch' ? 227 : 360, h: device === 'watch' ? 227 : 640, round: device === 'watch' };
    const wrap = el('div', 'device pending ' + device);
    const screen = el('div', 'screen' + (device === 'watch' && !prof.round ? ' square' : ''));
    const scale = device === 'watch' ? Math.min(1.1, 240 / prof.w) : Math.min(440 / prof.h, 520 / prof.w);
    screen.style.width = Math.round(prof.w * scale) + 'px';
    screen.style.height = Math.round(prof.h * scale) + 'px';
    screen.appendChild(el('div', 'splash', ((document.title || cfg.appId).trim().charAt(0) || '?').toUpperCase()));
    // The app's startup screen, as the index shows it: there is none for a build, or before a first run.
    if (cfg.appId.indexOf(':') < 0) {
      const img = new Image(); img.alt = ''; img.className = 'shot';
      img.onerror = () => img.remove();
      img.src = '/simulator/' + encodeURIComponent(cfg.appId) + '/startup/' + device + '.png';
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
    if (SDKS.length > 1) {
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
    const root = ${'$'}('sim-add'); root.innerHTML = '';
    for (const d of available) {
      const p = plan.get(d);
      if (p.shown || p.state === 'running') continue;
      if (sessionDevices && !sessionDevices.includes(d)) continue;
      const sel = el('select', 'add'); sel.setAttribute('aria-label', 'Add a ' + d);
      const head = el('option', null, '+ Add ' + d + '…'); head.value = ''; sel.appendChild(head);
      profilesOf(d).forEach((o) => { const opt = el('option', null, o.label); opt.value = o.id; sel.appendChild(opt); });
      sel.onchange = () => { if (!sel.value) return; p.profile = sel.value; startDevices([d]); };
      root.appendChild(sel);
    }
    root.hidden = !root.children.length;
  }

  function renderPlan() {
    const root = ${'$'}('sim-devices');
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
    ${'$'}('sim-start').hidden = !!session || !idle.length;
    ${'$'}('sim-start').textContent = idle.length > 1 ? 'Start both' : 'Start';
  }

  function tickCard(d) {
    const p = plan.get(d), c = cards.get(d);
    if (!c || !c.status) return;
    c.status.textContent = progressText(d, p);
    const boot = p.initial && stageInfo && p.state !== 'starting';
    if (boot) { c.bar.max = stageInfo.steps; c.bar.value = stageInfo.step; } else c.bar.removeAttribute('value');
    c.elapsed.textContent = Math.round((Date.now() - (p.since || Date.now())) / 1000) + ' s';
  }
  setInterval(() => available.forEach(tickCard), 1000);

  // Start [list]: with no session, a session that starts them (and holds the app's other devices,
  // waiting); with one, each joins it once it is live.
  async function startDevices(list) {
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
    const devices = (pairable ? available : now).map((d) => {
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
    }
    flushQueued();
  }

  function resetPlan() {
    sessionDevices = null; stageInfo = null;
    for (const d of available) { const p = plan.get(d); p.state = 'idle'; p.initial = false; }
    renderPlan();
  }


  // The app's releases, newest first; the first is what runs when none is asked for.
  function setVersions(versions) {
    const sel = ${'$'}('sim-version'); const was = sel.value; sel.innerHTML = '';
    versions.forEach((v, i) => { const o = document.createElement('option'); o.value = v; o.textContent = i ? v : v + ' (latest)'; sel.appendChild(o); });
    const wanted = was || params.get('version'); if (wanted && versions.includes(wanted)) sel.value = wanted;
    ${'$'}('sim-version-wrap').hidden = versions.length < 2;
  }

  async function discover() {
    if (cfg.modes.length) { setModes(cfg.modes); setVersions(cfg.versions || []); return; }
    try {
      const r = await fetch(cfg.api + '/apps', { headers: headers(), credentials: 'same-origin' });
      const apps = r.ok ? await r.json() : [];
      const app = apps.find((a) => a.appId === cfg.appId);
      if (app) { ${'$'}('sim-title').textContent = app.label; document.title = app.label; setModes(app.modes); setVersions(app.versions || []); }
    } catch (_) {}
  }

  async function start() {
    // One launch at a time: Run, `?run=1` and an embed's start can race while the app is discovered.
    if (session || ${'$'}('sim-start').disabled) return;
    say(''); ${'$'}('sim-start').disabled = true;
    const devices = startBody();
    const mode = devices ? undefined : (${'$'}('sim-mode').value || params.get('mode') || undefined);
    renderPlan();
    const version = ${'$'}('sim-version').value || params.get('version') || undefined;
    let r;
    try {
      r = await fetch(cfg.startPath || (cfg.api + '/apps/' + encodeURIComponent(cfg.appId) + '/sessions'), {
        method: 'POST', headers: headers(), credentials: 'same-origin',
        body: JSON.stringify({ mode, version, embedToken, embed: cfg.embed, devices, start: params.get('start') || undefined }),
      });
    } catch (e) { ${'$'}('sim-start').disabled = false; resetPlan(); say('Could not reach the server.'); return; }
    const body = await r.json().catch(() => ({}));
    if (!r.ok) {
      ${'$'}('sim-start').disabled = false;
      resetPlan();
      if (body.code === 'simulator_sign_in_required' && cfg.signIn) {
        // Signed out: say so with the way in, which comes back to this page.
        say('Sign in to run this app. ');
        const a = document.createElement('a');
        a.href = cfg.signIn + '?return=' + encodeURIComponent(location.pathname + location.search);
        a.textContent = 'Sign in with GitHub';
        ${'$'}('sim-message').appendChild(a);
        toParent('error', { code: body.code, reason: body.reason });
        return;
      }
      say(body.reason || ('The simulator could not start (' + r.status + ').'));
      toParent('error', { code: body.code, reason: body.reason });
      return;
    }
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
    ${'$'}('sim-start').hidden = true; ${'$'}('sim-audio').hidden = false; ${'$'}('sim-stop').hidden = false; ${'$'}('sim-tools').hidden = false; ${'$'}('sim-mode-wrap').hidden = true; ${'$'}('sim-version-wrap').hidden = true;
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
      send({ type: 'hello', binary: canBitmap && !!utf8, codecs: ['jpeg', 'png'], ack: true, audio: true });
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
    }
    const nw = w || source.width, nh = h || source.height;
    if (nw && nh && (s.w !== nw || s.h !== nh)) { s.w = nw; s.h = nh; size(s); }
    s.wait.hidden = true;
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
    const s = screens.get(m.device);
    if (!s) { ackFrame(m.seq); return; }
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

  function fire(cmd, args, device) { send(Object.assign({ type: 'command', cmd }, device ? { device } : {}, args || {})); }

  function onMessage(m) {
    switch (m.type) {
      case 'stage': {
        // Each device's card shows where it is; the old progress strip stays hidden.
        onDeviceStates(m);
        ${'$'}('sim-devices').classList.toggle('asleep', m.stage === 'paused' || m.stage === 'hibernated');
        ${'$'}('sim-devices').dataset.label = m.label;
        asleep = m.stage === 'paused' || m.stage === 'hibernated';
        if (asleep) { stopAudioNodes(); audioLevels.clear(); updateAudioUi(); }
        ${'$'}('sim-stage-label').textContent = m.label;
        ${'$'}('sim-progress').value = m.step; ${'$'}('sim-progress').max = m.steps;
        ${'$'}('sim-stage-elapsed').textContent = Math.round(m.elapsedMillis / 1000) + ' s';
        if (m.stage === 'failed' && m.diagnostics) log(m.diagnostics.join('\n'));
        toParent('stage', { stage: m.stage, label: m.label, step: m.step, steps: m.steps });
        break;
      }
      case 'lane': {
        // A lane that changes only what a device shows (a view switch) keeps the settings and
        // control panels: reloading them queues a command per panel ahead of the next frame.
        const same = lane && laneKey(lane) === laneKey(m);
        lane = m; buildDevices(m); onLanePlan(m);
        if (!same) { initDisplay(m); loadControls(m); }
        countdown(m.remainingMillis); toParent('lane', { mode: m.mode, devices: m.devices, commands: m.commands }); break; }
      case 'audio': {
        const view = m.pcmBase64 ? base64ToDataView(m.pcmBase64) : null;
        onAudioPacket(m, view);
        break;
      }
      case 'frame': {
        const s = screens.get(m.device); if (!s) { ackFrame(m.seq); break; }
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
        log('[' + m.device + '] ' + (e.event || '?') + ' ' + JSON.stringify(Object.fromEntries(Object.entries(e).filter(([k]) => k !== 'event'))));
        toParent('event', { device: m.device, event: e });
        break;
      }
      case 'result': {
        if (m.id != null && pending.has(m.id)) { pending.get(m.id)(m); pending.delete(m.id); }
        else if (!m.ok) log('error: ' + m.error);
        break;
      }
      case 'error': log('error: ' + (m.message || '')); break;
      case 'ended': if (session) forgetLaunch(session.sessionId); ended(m); break;
    }
  }

"""

/** The rest of the viewer's script, from its control panels on. */
private const val SIMULATOR_JS_CONTROLS =
  """  // Control panels: a plugin's (or the simulator's own) user-facing values, such as Health
  // Services' steps or the device's location. On the page are the panels the app is using (each
  // opens by itself when the app starts using it), those it has used this session, and those the
  // person added from the menu; the menu lists the rest. Added panels are kept for the app in this
  // browser (`localStorage`, `sim-panels:<appId>`), and each has a × to take it off again.
  const panels = new Map();
  const PINS_KEY = 'sim-panels:' + cfg.appId;
  let pins = (() => { try { const v = JSON.parse(localStorage.getItem(PINS_KEY) || '[]'); return Array.isArray(v) ? v : []; } catch (_) { return []; } })();
  function savePins() { try { localStorage.setItem(PINS_KEY, JSON.stringify(pins)); } catch (_) {} }
  // The panels the app has used this session, by key: kept when a new lane reloads the panels (a
  // device joining), forgotten when the session ends.
  const usedPanels = new Set();
  function controlsReset(sessionEnded) { panels.forEach((e) => { try { e.player && e.player.destroy(); } catch (_) {} }); panels.clear(); if (sessionEnded) usedPanels.clear(); const root = ${'$'}('sim-controls'); root.innerHTML = ''; root.hidden = true; }
  const onPage = (e) => e.active || usedPanels.has(e.key) || pins.includes(e.key);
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
    placePanel(e);
    if (!e.det.open) { e.programmatic = true; e.det.open = true; }
    fit(e); controlsBar();
    e.det.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
  }
  function removePanel(key) {
    const e = panels.get(key); if (!e) return;
    pins = pins.filter((k) => k !== key); savePins();
    usedPanels.delete(key); placePanel(e); controlsBar();
  }
  // The menu of the panels not on the page, by title (and device, with several).
  function controlsBar() {
    const root = ${'$'}('sim-controls');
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
    off.forEach((e) => { const o = document.createElement('option'); o.value = e.key; o.textContent = e.title + (several ? ' · ' + e.device : ''); sel.appendChild(o); });
    bar.hidden = off.length === 0;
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
  async function loadControls(m) {
    controlsReset();
    if (!m.commands || m.commands.indexOf('controls') < 0) return;
    for (const d of m.devices) {
      const r = await command('controls', { op: 'list' }, d.device);
      if (r && r.ok && r.result && Array.isArray(r.result.panels)) r.result.panels.forEach((p) => showPanel(d.device, p));
    }
  }
  // Each panel is a Remote Compose document that draws the whole panel, played by rc-players'
  // TypeScript player: the plugin's own, or one written from its controls. The simulator's values
  // are set as the document's named values; the document reports an edit as a host action named
  // for the control's key, carrying the new value, which is sent back as `controls set`. Free text
  // is the one custom component (rc:input/text). The player is loaded the first time a panel
  // needs it.
  let rcPlayer = null;
  function loadRcPlayer() {
    if (!rcPlayer) rcPlayer = new Promise((resolve, reject) => {
      if (window.RC && window.RC.RcdPlayer) { resolve(window.RC); return; }
      const script = document.createElement('script');
      script.src = '/rc-player/bundle.js';
      script.onload = () => (window.RC && window.RC.RcdPlayer ? resolve(window.RC) : reject(new Error('no player')));
      script.onerror = () => reject(new Error('the player did not load'));
      document.head.appendChild(script);
    });
    return rcPlayer;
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
    const root = ${'$'}('sim-controls');
    const k = device + '/' + p.id;
    let entry = panels.get(k);
    if (!entry) {
      const det = document.createElement('details');
      const sum = document.createElement('summary');
      const title = document.createElement('strong'); title.textContent = p.title || p.id;
      const badge = document.createElement('span'); badge.className = 'badge';
      sum.append(title, badge);
      if (lane && lane.devices && lane.devices.length > 1) { const on = document.createElement('span'); on.className = 'badge'; on.textContent = device; sum.appendChild(on); }
      const unpin = document.createElement('button'); unpin.type = 'button'; unpin.className = 'unpin'; unpin.textContent = '×';
      unpin.title = 'Remove this panel'; unpin.setAttribute('aria-label', 'Remove ' + (p.title || p.id)); unpin.hidden = true;
      unpin.addEventListener('click', (ev) => { ev.preventDefault(); ev.stopPropagation(); removePanel(k); });
      sum.appendChild(unpin);
      det.appendChild(sum);
      const canvas = document.createElement('canvas'); canvas.className = 'rc'; canvas.setAttribute('aria-label', (p.title || p.id) + ' controls');
      const stage = document.createElement('div'); stage.className = 'rc-stage'; stage.appendChild(canvas);
      det.appendChild(stage);
      entry = { key: k, device, unpin, det, badge, canvas, title: p.title || p.id, controls: p.controls || [], controlsKey: JSON.stringify(p.controls || []), gen: 0, drafts: new Map(), pending: new Map(), host: null, player: null, touched: false, active: null, order: p.order || 0 };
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
      controlsBar();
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
    const maxH = Math.min(window.innerHeight - 160, s.device === 'watch' ? 360 : 720);
    const maxW = s.device === 'watch' ? 360 : Math.max(240, (window.innerWidth - 64) / (screens.size || 1));
    const scale = Math.min(maxH / s.h, maxW / s.w, 1);
    s.screen.style.width = Math.round(s.w * scale) + 'px';
    s.screen.style.height = Math.round(s.h * scale) + 'px';
  }
  window.addEventListener('resize', () => screens.forEach(size));

  function key(device, name) { return command('key', { key: name }, device); }

  const foldState = new Map();
  function buildDevices(m) {
    const root = ${'$'}('sim-devices'); root.querySelectorAll('.device.live').forEach((e) => e.remove()); screens.clear();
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
      const keys = document.createElement('div'); keys.className = 'keys';
      const button = (text, title, fn) => { const b = document.createElement('button'); b.type = 'button'; b.textContent = text; b.title = title; b.onclick = () => { fn(); wrap.focus(); }; keys.appendChild(b); };
      button('◁', 'Back', () => command('back', {}, device));
      if (m.launcher) button('○', 'Home', () => command('home', {}, device));
      if (device === 'phone' && allowed.has('rotate')) button('⟳', 'Rotate', () => command('rotate', {}, device));
      // A foldable: close it to its outer screen and open it again, and turn its fold through
      // flat, half open like a book, and half open on a table.
      // The fold as last set here, kept across a new lane of the same session (a reconnect, a
      // device added), which names the profile the device started with, not what it has been
      // folded to since. A new session starts from its own profile.
      if (device === 'phone' && String(d.profile || '').startsWith('foldable')) {
        const foldKey = (session ? session.sessionId : '') + '/' + device;
        const fold = foldState.get(foldKey) || { open: d.profile === 'foldable', posture: 0 };
        foldState.set(foldKey, fold);
        const postures = ['flat', 'book', 'tabletop'];
        if (allowed.has('device')) button('⧉', 'Fold or unfold', () => {
          fold.open = !fold.open; fold.posture = 0;
          command('device', { value: fold.open ? 'foldable' : 'foldable-folded' }, device);
        });
        if (allowed.has('posture')) button('⌳', 'Posture: flat, book, tabletop', () => {
          if (!fold.open) return;
          fold.posture = (fold.posture + 1) % postures.length;
          command('posture', { value: postures[fold.posture] }, device);
        });
      }
      if (device === 'watch') {
        button('▲', 'Crown up', () => command('rotary', { delta: 1, count: 3 }, device));
        button('▼', 'Crown down', () => command('rotary', { delta: -1, count: 3 }, device));
        button('●', 'Side button', () => key(device, 'STEM_PRIMARY'));
      }
      const name = document.createElement('div'); name.className = 'name'; name.textContent = device;
      wrap.append(screen, keys);
      // A device with more than its own display (a phone's AI glasses): which one this view shows.
      if (d.displays && d.displays.length > 1) {
        const views = document.createElement('div'); views.className = 'views'; views.setAttribute('role', 'group'); views.setAttribute('aria-label', device + ' display');
        d.displays.forEach((shown, i) => {
          const b = document.createElement('button'); b.type = 'button';
          b.textContent = i === 0 ? device[0].toUpperCase() + device.slice(1) : shown.name === 'ProjectionDisplay' ? 'Glasses' : shown.name;
          b.title = shown.name + ' (' + shown.widthPx + '×' + shown.heightPx + ')';
          const on = shown.id === d.display; b.setAttribute('aria-pressed', on ? 'true' : 'false'); if (on) b.className = 'on';
          b.onclick = () => { if (!on) send({ type: 'view', device, display: shown.id }); wrap.focus(); };
          views.appendChild(b);
        });
        wrap.appendChild(views);
      }
      wrap.appendChild(name); root.appendChild(wrap);
      // Showing AI glasses' display: the wheel and the arrows stroke its touchpad, as on the glasses.
      const glasses = (d.displays || []).some((x) => x.id === d.display && x.name === 'ProjectionDisplay');
      const s = { device, wrap, screen, canvas, ctx, img, wait, w: d.widthPx, h: d.heightPx, drawnSeq: 0, glasses };
      screens.set(device, s); size(s);
      wireInput(s, allowed);
    }
    const first = screens.values().next().value; if (first) first.wrap.focus();
  }

  function wireInput(s, allowed) {
    const point = (e) => {
      const r = s.screen.getBoundingClientRect();
      const bw = s.screen.clientLeft, bh = s.screen.clientTop;
      const cw = s.screen.clientWidth || 1, ch = s.screen.clientHeight || 1;
      const w = s.w || 1, h = s.h || 1;
      const x = Math.max(0, Math.min(w, (e.clientX - r.left - bw) / cw * w));
      const y = Math.max(0, Math.min(h, (e.clientY - r.top - bh) / ch * h));
      return { x: Math.round(x * 10) / 10, y: Math.round(y * 10) / 10 };
    };
    let activePointerId = null, move = null, raf = 0;
    const flush = () => { raf = 0; if (move) { fire('touch', Object.assign({ action: 'move' }, move), s.device); move = null; } };
    s.screen.addEventListener('pointerdown', (e) => {
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      e.preventDefault(); s.wrap.focus();
      // A paused or sleeping session: this touch wakes it, rather than landing on a stale frame.
      if (asleep) { send({ type: 'wake' }); return; }
      if (activePointerId !== null) return;
      s.screen.setPointerCapture(e.pointerId); activePointerId = e.pointerId;
      fire('touch', Object.assign({ action: 'down' }, point(e)), s.device);
    });
    s.screen.addEventListener('pointermove', (e) => {
      if (e.pointerId !== activePointerId) return; move = point(e); if (!raf) raf = requestAnimationFrame(flush);
    });
    const up = (e) => {
      if (e.pointerId !== activePointerId) return;
      activePointerId = null;
      if (raf) { cancelAnimationFrame(raf); raf = 0; }
      flush();
      fire('touch', Object.assign({ action: 'up' }, point(e)), s.device);
      setTimeout(() => send({ type: 'requestFrame' }), 120);
    };
    s.screen.addEventListener('pointerup', up);
    s.screen.addEventListener('pointercancel', up);
    let wheelX = 0, wheelY = 0, wheelDx = 0, wheelDy = 0, wheelRaf = 0, lastStroke = 0;
    // One touchpad stroke at a time, at most one a stroke's length apart (150 ms).
    const stroke = (gesture) => {
      const now = performance.now();
      if (now - lastStroke < 150) return;
      lastStroke = now;
      fire('touchpad', { gesture }, s.device);
    };
    const flushWheel = () => {
      wheelRaf = 0;
      const dx = wheelDx, dy = wheelDy;
      wheelDx = 0; wheelDy = 0;
      if (!dx && !dy) return;
      if (s.glasses && allowed.has('touchpad')) {
        if (dy) stroke(dy > 0 ? 'swipe_forward' : 'swipe_backward');
      } else if (s.device === 'watch') {
        const delta = Math.max(-20, Math.min(20, Math.round((-dy / 64) * 1000) / 1000));
        if (delta) fire('rotary', { delta, count: 1, settleMs: 0 }, s.device);
      } else if (allowed.has('scroll')) {
        const vscroll = Math.max(-50, Math.min(50, Math.round((-dy / 64) * 1000) / 1000));
        const hscroll = Math.max(-50, Math.min(50, Math.round((dx / 64) * 1000) / 1000));
        if (vscroll || hscroll) fire('scroll', { x: wheelX, y: wheelY, vscroll, hscroll }, s.device);
      } else {
        const delta = dy > 0 ? -1 : 1;
        const cx = (s.w || 0) / 2, cy = (s.h || 0) / 2, sdy = (s.h || 0) * 0.25 * delta;
        fire('swipe', { x1: cx, y1: cy - sdy, x2: cx, y2: cy + sdy, durationMs: 150 }, s.device);
      }
    };
    s.screen.addEventListener('wheel', (e) => {
      e.preventDefault();
      if (asleep) { send({ type: 'wake' }); return; }
      const unit = e.deltaMode === 1 ? 20 : (e.deltaMode === 2 ? 480 : 1);
      const dx = (e.shiftKey && !e.deltaX ? e.deltaY : e.deltaX) * unit;
      const dy = (e.shiftKey && !e.deltaX ? 0 : e.deltaY) * unit;
      const p = point(e);
      wheelX = p.x; wheelY = p.y;
      wheelDx += dx; wheelDy += dy;
      if (!wheelRaf) wheelRaf = requestAnimationFrame(flushWheel);
    }, { passive: false });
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

  const stamp = () => new Date().toISOString().replace(/\.\d+Z${'$'}/, '').replace(/[-:]/g, '').replace('T', '-');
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
  function screenshot() {
    const when = stamp();
    screens.forEach((s) => {
      const name = fileStem() + (screens.size > 1 ? s.device + '-' : '') + when + '.png';
      if (s.canvas) {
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
    loop();
    const btn = ${'$'}('sim-record');
    btn.classList.add('on'); btn.setAttribute('aria-pressed', 'true'); btn.title = 'Stop recording and save the video';
    const tick = () => {
      const left = Date.now() - recordStarted;
      if (left >= RECORD_MAX_MS) { stopRecording(); return; }
      const sec = Math.floor(left / 1000);
      btn.textContent = '■ ' + Math.floor(sec / 60) + ':' + String(sec % 60).padStart(2, '0');
    };
    tick(); recordTimer = setInterval(tick, 500);
  }

  function stopRecording() {
    if (!recorder) return;
    const rec = recorder; recorder = null;
    cancelAnimationFrame(recordRaf); clearInterval(recordTimer);
    try { if (rec.state !== 'inactive') rec.stop(); } catch (_) {}
    const btn = ${'$'}('sim-record');
    btn.classList.remove('on'); btn.setAttribute('aria-pressed', 'false'); btn.textContent = 'Record'; btn.title = 'Record the screen as a video';
  }

  // The theme and font size the devices have, read once they are up. A watch takes Wear OS's font
  // sizes (0.94× to 1.24×), not a phone's, so each kind of device has its own Font menu.
  const FONT_SELECTS = { phone: 'sim-font', watch: 'sim-watch-font' };

  async function initDisplay(m) {
    const allowed = new Set(m.commands);
    const wrap = ${'$'}('sim-display');
    const kinds = new Set(m.devices.map((d) => d.device));
    const paired = kinds.has('phone') && kinds.has('watch');
    ${'$'}('sim-font-label').textContent = paired ? 'Phone font' : 'Font';
    ${'$'}('sim-watch-font-label').textContent = paired ? 'Watch font' : 'Font';
    ${'$'}('sim-theme').parentElement.hidden = !allowed.has('uimode');
    for (const [kind, id] of Object.entries(FONT_SELECTS)) {
      ${'$'}(id).parentElement.hidden = !allowed.has('fontScale') || !kinds.has(kind);
    }
    wrap.hidden = !allowed.has('uimode') && !allowed.has('fontScale');
    if (wrap.hidden || !allowed.has('display')) return;
    let themed = false;
    for (const d of m.devices) {
      const r = await command('display', {}, d.device);
      if (!r || !r.ok || !r.result) continue;
      if (!themed) { ${'$'}('sim-theme').value = r.result.night ? 'yes' : 'no'; themed = true; }
      const font = ${'$'}(FONT_SELECTS[d.device] || 'sim-font');
      const scale = Number(r.result.fontScale) || 1;
      let best = font.options[0];
      for (const o of font.options) if (Math.abs(Number(o.value) - scale) < Math.abs(Number(best.value) - scale)) best = o;
      font.value = best.value;
    }
  }

  async function displayAll(cmd, args, kind) {
    for (const device of screens.keys()) {
      if (kind && (FONT_SELECTS[device] ? device : 'phone') !== kind) continue;
      const r = await command(cmd, args, device);
      if (r && !r.ok) log('error: ' + cmd + ': ' + (r.error || ''));
    }
    setTimeout(() => send({ type: 'requestFrame' }), 300);
  }

  let timer = 0;
  function countdown(ms) {
    const until = Date.now() + ms; clearInterval(timer);
    const tick = () => {
      const left = Math.max(0, until - Date.now());
      const m = Math.floor(left / 60000), s = Math.floor(left / 1000) % 60;
      ${'$'}('sim-remaining').textContent = m + ':' + String(s).padStart(2, '0') + ' left';
    };
    tick(); timer = setInterval(tick, 1000);
  }

  function ended(m) {
    if (!session) return;
    const reason = m.reason || (m.stage === 'live' ? '' : 'The session ended.');
    session = null; clearInterval(timer); ${'$'}('sim-remaining').textContent = '';
    controlsReset(true);
    audioEnabled = false; audioLevels.clear(); clearTimeout(audioDecayTimer); stopAudioNodes(); updateAudioUi();
    if (ws) { try { ws.close(); } catch (_) {} ws = null; }
    if (fsOn) exitFull();
    stopRecording(); ${'$'}('sim-tools').hidden = true; ${'$'}('sim-display').hidden = true;
    ${'$'}('sim-audio').hidden = true; ${'$'}('sim-stop').hidden = true; ${'$'}('sim-start').hidden = false; ${'$'}('sim-start').disabled = false;
    lane = null; ${'$'}('sim-devices').querySelectorAll('.device.live').forEach((e) => e.remove()); screens.clear();
    resetPlan();
    setModes(Array.from(${'$'}('sim-mode').options).map((o) => o.value));
    setVersions(Array.from(${'$'}('sim-version').options).map((o) => o.value));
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
    const n = ${'$'}('sim-fs-nav'); n.classList.remove('dim');
    clearTimeout(navTimer); navTimer = setTimeout(() => n.classList.add('dim'), 3000);
  }

  async function enterFull() {
    const root = document.documentElement;
    try {
      if (root.requestFullscreen) await root.requestFullscreen({ navigationUI: 'hide' });
      else if (root.webkitRequestFullscreen) root.webkitRequestFullscreen();
    } catch (_) { /* Not offered here: the page is filled instead. */ }
    fsOn = true; document.body.classList.add('fs'); ${'$'}('sim-fs-nav').hidden = false; peekNav();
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
    fsOn = false; document.body.classList.remove('fs'); ${'$'}('sim-fs-nav').hidden = true; clearTimeout(navTimer);
    if (wakeLock) { wakeLock.release().catch(() => {}); wakeLock = null; }
    if (document.fullscreenElement && document.exitFullscreen) document.exitFullscreen().catch(() => {});
    screens.forEach(size);
  }

  document.addEventListener('fullscreenchange', () => { if (!document.fullscreenElement && fsOn) exitFull(); });
  ${'$'}('sim-full').onclick = enterFull;
  ${'$'}('sim-fs-nav').addEventListener('click', (e) => {
    const b = e.target.closest('button'); if (!b) return;
    peekNav();
    if (b.dataset.k === 'exit') exitFull(); else if (session) command(b.dataset.k, {}, 'phone');
  });
  ${'$'}('sim-start').onclick = start;
  ${'$'}('sim-audio').onclick = toggleAudio;
  ${'$'}('sim-stop').onclick = stop;
  ${'$'}('sim-shot').onclick = screenshot;
  ${'$'}('sim-record').onclick = () => (recorder ? stopRecording() : startRecording());
  ${'$'}('sim-theme').onchange = (e) => displayAll('uimode', { night: e.target.value });
  ${'$'}('sim-font').onchange = (e) => displayAll('fontScale', { value: Number(e.target.value) }, 'phone');
  ${'$'}('sim-watch-font').onchange = (e) => displayAll('fontScale', { value: Number(e.target.value) }, 'watch');

  // The embedding page's API: start, stop and commands, from the parent window alone, and only
  // when it is one of the app's listed origins. The server applies the viewer's command policy.
  window.addEventListener('message', async (e) => {
    if (!parentOrigin || e.source !== window.parent || e.origin !== parentOrigin) return;
    const m = e.data || {};
    if (m.target !== 'compose-preview-simulator') return;
    if (m.type === 'start') { if (!session) { if (m.mode) { ${'$'}('sim-mode').value = m.mode; initPlan(cfg.modes.length ? cfg.modes : Array.from(${'$'}('sim-mode').options).map((o) => o.value), m.mode); } start(); } return; }
    if (m.type === 'stop') { stop(); return; }
    if (m.type === 'command' && typeof m.cmd === 'string') {
      const args = Object.assign({}, m.args || {});
      const r = session ? await command(m.cmd, args, m.device) : { ok: false, error: 'no session is running' };
      toParent('result', { id: m.id, ok: r.ok, result: r.result, error: r.error });
    }
  });

  // `?run=1` (the index's launch buttons) starts the app once discovered, unless a session is being
  // resumed. It is dropped from the address first, so a reload after the session ends does not
  // start another.
  (async () => {
    await discover();
    const resumed = await resumeLaunch();
    if (params.get('run') !== '1' || cfg.embed) return;
    params.delete('run');
    history.replaceState(null, '', location.pathname + (params.toString() ? '?' + params : '') + location.hash);
    if (!resumed) start();
  })();
  toParent('ready', { appId: cfg.appId, modes: cfg.modes });
})();
"""
