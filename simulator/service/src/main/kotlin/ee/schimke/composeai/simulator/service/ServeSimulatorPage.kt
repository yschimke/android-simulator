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
<link rel="stylesheet" href="${SimulatorWebAssets.url("viewer.css")}">
</head><body>$body${simulatorFooter()}</body></html>"""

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
    <span id="sim-camera" class="camera-ask" role="group" aria-label="Camera" hidden><span id="sim-camera-text"></span> <button id="sim-camera-mine" type="button">Use my camera</button> <button id="sim-camera-card" type="button">Test card</button></span>
    <span id="sim-mic" class="camera-ask" role="group" aria-label="Microphone" hidden><span id="sim-mic-text"></span> <button id="sim-mic-mine" type="button">Use my microphone</button> <button id="sim-mic-quiet" type="button">Silence</button></span>
    <span id="sim-tools" class="tools" hidden>
      <button id="sim-shot" type="button" title="Save the screen as a PNG">Screenshot</button>
      <button id="sim-record" type="button" aria-pressed="false" title="Record the screen as a video">Record</button>
      <button id="sim-record-scenario" type="button" aria-pressed="false" title="Record inputs as a scenario YAML">Record scenario</button>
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
  <details id="sim-logcat" class="logcat" hidden><summary>Logcat</summary>
    <div class="logcat-bar">
      <select id="sim-logcat-device" aria-label="Device"></select>
      <select id="sim-logcat-level" aria-label="Lowest level"><option value="V">Verbose</option><option value="D" selected>Debug</option><option value="I">Info</option><option value="W">Warn</option><option value="E">Error</option></select>
      <input id="sim-logcat-filter" type="search" placeholder="Filter tag or message" aria-label="Filter tag or message">
      <button id="sim-logcat-pause" type="button" aria-pressed="false">Pause</button>
      <button id="sim-logcat-clear" type="button" title="Clear what is shown">Clear</button>
      <span id="sim-logcat-status" class="muted"></span>
    </div>
    <div id="sim-logcat-rows" class="logcat-rows" role="log" aria-live="off"></div>
  </details>
  <p id="sim-message" class="message" role="status" hidden></p>
  <details id="sim-log-wrap" class="log"${if (embed) " hidden" else ""}><summary>Events</summary><ol id="sim-log"></ol></details>
</main>
<script type="application/json" id="sim-config">$config</script>
<script src="${SimulatorWebAssets.url("viewer.js")}"></script>"""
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
      apps.isNotEmpty() -> simulatorRepoGroups(apps, shots)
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
 * [apps] grouped by GitHub repository, alphabetically, with apps of no known repository last under
 * "Other apps". The repositories flow as cards, each as wide as its apps, so repositories of one
 * app share a line. Each starts collapsed to one row of its apps' startup screens ([shots]: when
 * each device's was taken, by app id); expanding it shows each app's launch buttons and details.
 * Repositories and apps can be starred; the visitor's stars and which repositories are open are
 * kept in this browser (`localStorage`). Starred repositories go first, and starred apps also
 * appear in a "Favourite apps" card at the top. An expanded repository takes a whole line.
 */
private fun simulatorRepoGroups(
  apps: List<SimulatorAppSummaryV1>,
  shots: Map<String, Map<String, Long>>,
): String {
  class Group(val name: String?) {
    val apps = mutableListOf<SimulatorAppSummaryV1>()
  }
  val groups = linkedMapOf<String, Group>()
  fun group(repository: String?): Group {
    val key = repository?.lowercase().orEmpty()
    return groups.getOrPut(key) { Group(repository) }
  }
  apps.forEach { group(it.repository).apps += it }
  val sorted = groups.entries.sortedWith(compareBy({ it.key.isEmpty() }, { it.key }))
  val sections =
    sorted.joinToString("") { (key, g) ->
      val count = g.apps.size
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
      val tiles = g.apps.joinToString("") { simulatorAppTile(it, shots[it.appId].orEmpty()) }
      val items = g.apps.joinToString("") { simulatorAppItem(it, shots[it.appId].orEmpty()) }
      """<section class="repo" data-repo="${html(key)}">$heading""" +
        """<ul class="strip">$tiles</ul><ul class="apps" hidden>$items</ul></section>"""
    }
  val favourites =
    """<section class="repo favs" id="sim-fav-apps" hidden><h2><span class="star">★</span>""" +
      """<span class="title"><span class="rname">Favourite apps</span></span></h2><ul class="strip"></ul></section>"""
  return """<div id="sim-repos">$favourites$sections</div><script src="${SimulatorWebAssets.url("favourites.js")}"></script>"""
}

/**
 * An app's startup screen: the phone's, with the watch's beside it for an app with both, or a
 * placeholder shaped like its first device until a session has booted it.
 */
private fun simulatorThumb(app: SimulatorAppSummaryV1, taken: Map<String, Long>): String {
  fun img(device: String) =
    """<img class="shot $device" loading="lazy" alt="" """ +
      """src="/simulator/${html(app.appId)}/startup/$device.png?t=${taken.getValue(device)}">"""
  val pairedDevices = listOf("phone", "watch").filter { it in taken }
  val devices =
    if (pairedDevices.isNotEmpty()) pairedDevices
    else SimulatorDevice.entries.map { it.id }.filter { it in taken }.take(1)
  val primaryDevice =
    when {
      "phone" in app.packages || "phone" in app.modes -> "phone"
      "watch" in app.packages || "watch" in app.modes -> "watch"
      else -> app.packages.keys.firstOrNull() ?: app.modes.firstOrNull() ?: "phone"
    }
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

/** The launch button label for each device mode. */
private val SIMULATOR_MODE_BUTTONS =
  mapOf(
    "phone" to "Phone",
    "watch" to "Watch",
    "paired" to "Paired",
    "tv" to "TV",
    "glimmer" to "Glasses",
    "xr" to "XR",
    "quest" to "Quest",
    "car" to "Car",
  )

/** The index's launch button icon for each device mode. */
private val SIMULATOR_MODE_ICONS: Map<String, String> = run {
  fun phoneAt(x: Int) =
    """<rect x="$x" y="2" width="9" height="16" rx="2" fill="none" stroke="currentColor" stroke-width="1.6"/>""" +
      """<path d="M${x + 3} 15h3" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/>"""
  fun watchAt(cx: Int, r: Int) =
    """<path d="M${cx - 2} ${10 - r - 2.5}h4M${cx - 2} ${10 + r + 2.5}h4" stroke="currentColor" """ +
      """stroke-width="1.8" stroke-linecap="round"/>""" +
      """<circle cx="$cx" cy="10" r="$r" fill="none" stroke="currentColor" stroke-width="1.6"/>"""
  fun tv() =
    """<rect x="2" y="4" width="16" height="10" rx="1.5" fill="none" stroke="currentColor" stroke-width="1.6"/>""" +
      """<path d="M7 17h6" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/>"""
  fun glasses() =
    """<rect x="2" y="7" width="6" height="5" rx="1.5" fill="none" stroke="currentColor" stroke-width="1.6"/>""" +
      """<rect x="12" y="7" width="6" height="5" rx="1.5" fill="none" stroke="currentColor" stroke-width="1.6"/>""" +
      """<path d="M8 9.5h4" stroke="currentColor" stroke-width="1.6"/>"""
  fun headset() =
    """<path d="M3 7a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2v5a2 2 0 0 1-2 2h-2.5l-1.5-2h-2l-1.5 2H5a2 2 0 0 1-2-2z" """ +
      """fill="none" stroke="currentColor" stroke-width="1.6" stroke-linejoin="round"/>"""
  fun car() =
    """<path d="M3 12l1.5-4.5A2 2 0 0 1 6.4 6h7.2a2 2 0 0 1 1.9 1.5L17 12v4h-2v-1.5H5V16H3z" """ +
      """fill="none" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round"/>"""
  fun svg(body: String) =
    """<svg viewBox="0 0 20 20" width="18" height="18" aria-hidden="true">$body</svg>"""
  mapOf(
    "phone" to svg(phoneAt(5)),
    "watch" to svg(watchAt(10, 5)),
    "paired" to svg(phoneAt(1) + watchAt(15, 3)),
    "tv" to svg(tv()),
    "glimmer" to svg(glasses()),
    "xr" to svg(headset()),
    "quest" to svg(headset()),
    "car" to svg(car()),
  )
}

/** [text] as a JavaScript string literal that cannot close its `<script>` element. */
private fun jsString(text: String): String = JsonPrimitive(text).toString().replace("<", "\\u003c")

internal fun html(text: String): String =
  text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
