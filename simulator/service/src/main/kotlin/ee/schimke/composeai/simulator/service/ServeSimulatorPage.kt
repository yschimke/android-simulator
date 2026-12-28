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
  /** Markup shown under the bar in place of [banner], already escaped: a build's details. */
  bannerHtml: String? = null,
  /**
   * A build's repository (`owner/repo`) and its APKs' packages: how its page finds the app it is
   * of, as [buildsOf] does, where no list names the build any more.
   */
  repository: String? = null,
  packages: List<String> = emptyList(),
  /**
   * The API levels a device may run here, the default first ([SimulatorRuntime.sdks]). The viewer
   * stays on the default (API 37) and hides the API level picker unless `?sdk=` is in the URL.
   */
  sdks: List<Int> = emptyList(),
  /**
   * What else can run the app ([SimulatorRuntime.backends]): the page offers those that can now.
   */
  backends: List<SimulatorBackendV1> = emptyList(),
  /**
   * Whether the server chooses what runs a session that names nothing
   * ([SimulatorSessions.choosesBackend]): the page then shows no choice unless `?backend=` is in
   * the URL.
   */
  automaticBackend: Boolean = false,
  /**
   * The app's startup screens this caller may load, by name, each when it was taken
   * ([SimulatorAppSummaryV1.startupShots]): for a page that learns nothing from the app list (an
   * embed). Null leaves the page to learn them there.
   */
  startupShots: Map<String, Long>? = null,
): String {
  val config = buildJsonObject {
    put("sdks", JsonArray(sdks.map(::JsonPrimitive)))
    if (automaticBackend) put("automaticBackend", true)
    put(
      "backends",
      JsonArray(
        backends
          .filter { it.unavailable == null && !embed }
          .map {
            buildJsonObject {
              put("id", it.id)
              put("label", it.label)
              put("summary", it.summary)
              put("devices", JsonArray(it.devices.map(::JsonPrimitive)))
            }
          },
      ),
    )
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
    startupShots?.let { shots ->
      put("startupShots", buildJsonObject { shots.forEach { (name, at) -> put(name, at) } })
    }
    put("api", SIMULATOR_API)
    put("adminHeader", SIMULATOR_ADMIN_HEADER)
    startPath?.let { put("startPath", it) }
    repository?.let { put("repository", it) }
    if (packages.isNotEmpty()) put("packages", JsonArray(packages.map(::JsonPrimitive)))
    signInPath?.takeUnless { embed }?.let { put("signIn", it) }
  }
    .toString()
  // Inside <script>: never let a value close the element.
  .replace("<", "\\u003c")
  val home =
    if (embed) ""
    else """<a class="muted crumb" href="/">All apps</a><span class="muted crumb-sep">/</span>"""
  val bannerBlock =
    bannerHtml ?: banner?.let { """<p class="message muted">${html(it)}</p>""" }.orEmpty()
  val events =
    if (embed) ""
    else
      """<button type="button" role="tab" id="sim-tab-events" data-tab="events" aria-selected="false" aria-controls="sim-pane-events">Events</button>"""
  return """
<main class="sim ${if (embed) "embed" else "page"}">
  <header class="bar topbar">
    <div class="ident">$home<strong id="sim-title">${html(label ?: appId)}</strong>
      <span id="sim-mode-wrap" hidden><select id="sim-mode" aria-label="Device"></select></span>
      <span id="sim-version-wrap" hidden><select id="sim-version" aria-label="Version"></select></span>
      <span id="sim-backend-wrap" hidden><select id="sim-backend" aria-label="Runs on"></select></span>
      <span id="sim-keep-wrap" class="keep" hidden><label class="check" title="Start from what this app stored in your last session, such as a sign-in, and keep what this one leaves. Only sessions of your account get it."><input id="sim-keep" type="checkbox"> Keep app data</label><button id="sim-forget" class="link" type="button" hidden>Forget</button></span>
      <span id="sim-live" class="live-pill" hidden><i aria-hidden="true"></i><span id="sim-live-label">Live</span> <span id="sim-remaining" class="muted"></span></span>
    </div>
    <div class="actions">
      <button id="sim-start" class="primary" type="button" hidden>Start</button>
      <button id="sim-rec-indicator" class="rec-pill" type="button" hidden title="Stop recording and save the video">■ <span>0:00</span></button>
      <span id="sim-tools" class="tools" hidden>
        <span class="split" role="group" aria-label="Capture">
          <button id="sim-shot" type="button" title="Save a screenshot of every device (Alt+S)">$ICON_CAMERA<span class="lbl">Screenshot</span></button><button id="sim-capture-more" type="button" aria-haspopup="menu" aria-expanded="false" aria-label="More capture options" title="Copy, record video, record a scenario">$ICON_CARET</button>
        </span>
        <span id="sim-capture-menu" class="menu" role="menu" aria-label="Capture" hidden>
          <button id="sim-copy-shot" type="button" role="menuitem">Copy screenshot</button>
          <button id="sim-save-rc" type="button" role="menuitem" title="Save each screen as a Remote Compose document, its images in it (experimental)">Save as Remote Compose</button>
          <button id="sim-record" type="button" role="menuitem" aria-pressed="false" title="Record the screen as a video">Record video</button>
          <button id="sim-record-scenario" type="button" role="menuitem" aria-pressed="false" title="Record inputs as a scenario YAML">Record scenario</button>
        </span>
      </span>
      <button id="sim-audio" class="audio-btn icon-btn" type="button" hidden aria-pressed="false" aria-label="Unmute sound" title="Sound muted — click to unmute"><svg class="ico ico-off" viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 5.8H5l3.5-3v10.4L5 10.2H2.5a.7.7 0 0 1-.7-.7v-3a.7.7 0 0 1 .7-.7Z" fill="currentColor"/><path d="m11 6 3 4m0-4-3 4" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"/></svg><svg class="ico ico-on" viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 5.8H5l3.5-3v10.4L5 10.2H2.5a.7.7 0 0 1-.7-.7v-3a.7.7 0 0 1 .7-.7Z" fill="currentColor"/><path d="M10.8 5.4a3.6 3.6 0 0 1 0 5.2m2-7.2a6.4 6.4 0 0 1 0 9.2" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/></svg><span class="eq" aria-hidden="true"><i></i><i></i><i></i></span></button>
      <button id="sim-agent" class="icon-btn agent-btn" type="button" hidden title="Share this session with an agent, which drives it with you" aria-label="Share with an agent">$ICON_AGENT<span id="sim-agent-who" hidden></span></button>
      <button id="sim-watch" class="icon-btn agent-btn" type="button" hidden title="Let other people watch this session, without controlling it" aria-label="Share a view-only link">$ICON_WATCH<span id="sim-watch-who" hidden></span></button>
      <button id="sim-desktop" class="icon-btn" type="button" hidden title="Continue in the desktop app: stream this session, or run it on your computer" aria-label="Continue on desktop">$ICON_DESKTOP</button>
      <button id="sim-full" class="icon-btn" type="button" hidden title="Run the phone full screen, at this screen's own size" aria-label="Full screen">$ICON_FULL</button>
      <button id="sim-more" class="icon-btn" type="button" aria-haspopup="menu" aria-expanded="false" aria-label="More" title="Commands, shortcuts and layout">$ICON_MORE</button>
      <button id="sim-stop" class="danger" type="button" hidden title="End the session and shut the devices down">End session</button>
    </div>
  </header>
  $bannerBlock
  <div id="sim-prompts" class="prompts" aria-live="polite">
    <span id="sim-camera" class="camera-ask" role="group" aria-label="Camera" hidden>$ICON_CAMERA<span id="sim-camera-text"></span> <button id="sim-camera-mine" type="button" class="primary">Use my camera</button> <button id="sim-camera-card" type="button">Test card</button></span>
    <span id="sim-hosts" class="camera-ask" role="group" aria-label="Network" hidden>$ICON_GLOBE<span id="sim-hosts-text"></span> <button id="sim-hosts-allow" type="button" class="primary">Allow</button> <button id="sim-hosts-block" type="button">Block</button></span>
    <span id="sim-mic" class="camera-ask" role="group" aria-label="Microphone" hidden>$ICON_MIC<span id="sim-mic-text"></span> <button id="sim-mic-mine" type="button" class="primary">Use my microphone</button> <button id="sim-mic-quiet" type="button">Silence</button></span>
  </div>
  <div id="sim-workspace" class="workspace">
    <div class="stage-col">
      <section id="sim-stage" class="stage" hidden>
        <div class="label" id="sim-stage-label">Starting</div>
        <progress id="sim-progress" max="4" value="0"></progress>
        <div class="muted" id="sim-stage-elapsed"></div>
      </section>
      <section id="sim-devices" class="devices" aria-live="polite"></section>
      <div id="sim-fs-nav" class="fs-nav" role="toolbar" aria-label="Full screen" hidden><button type="button" data-k="back" title="Back" aria-label="Back">◁</button><button type="button" data-k="home" title="Home" aria-label="Home">○</button><button type="button" data-k="exit" title="Leave full screen" aria-label="Leave full screen">✕</button></div>
      <section id="sim-add" class="add-devices" aria-label="Add a device" hidden></section>
      <div id="sim-statusbar" class="statusbar" hidden><span id="sim-status-device"></span><span id="sim-status-keys" class="muted"></span><span class="grow"></span><button type="button" class="link" id="sim-status-palette">Commands <kbd data-mod>K</kbd></button><button type="button" class="link" id="sim-status-help">Shortcuts <kbd>?</kbd></button><button type="button" class="link" id="sim-status-tools" hidden>Tools <kbd></kbd></button></div>
    </div>
    <aside id="sim-side" class="side" aria-label="Tools" hidden>
      <div class="tabs" role="tablist" aria-label="Tools">
        <button type="button" role="tab" id="sim-tab-controls" data-tab="controls" aria-selected="true" aria-controls="sim-pane-controls">Controls</button>
        <button type="button" role="tab" id="sim-tab-logcat" data-tab="logcat" aria-selected="false" aria-controls="sim-pane-logcat" hidden>Logcat</button>
        <button type="button" role="tab" id="sim-tab-inspect" data-tab="inspect" aria-selected="false" aria-controls="sim-pane-inspect" hidden>Inspect</button>
        <button type="button" role="tab" id="sim-tab-app" data-tab="app" aria-selected="false" aria-controls="sim-pane-app" hidden>App</button>
        <button type="button" role="tab" id="sim-tab-storage" data-tab="storage" aria-selected="false" aria-controls="sim-pane-storage" hidden>Storage</button>
        $events
        <button type="button" class="side-close icon-btn" id="sim-side-close" title="Hide the side panel (Alt+B)" aria-label="Hide the side panel">✕</button>
      </div>
      <section id="sim-pane-controls" class="pane" role="tabpanel" aria-labelledby="sim-tab-controls">
        <p id="sim-controls-empty" class="muted empty">The app's simulated sensors and services (location, battery, health, …) appear here when it uses them.</p>
        <section id="sim-controls" class="controls" aria-label="Device controls" hidden></section>
      </section>
      <section id="sim-pane-logcat" class="pane" role="tabpanel" aria-labelledby="sim-tab-logcat" hidden>
        <div id="sim-logcat" class="logcat" hidden>
          <div class="logcat-bar">
            <select id="sim-logcat-device" aria-label="Device"></select>
            <select id="sim-logcat-level" aria-label="Lowest level"><option value="V">Verbose</option><option value="D" selected>Debug</option><option value="I">Info</option><option value="W">Warn</option><option value="E">Error</option></select>
            <input id="sim-logcat-filter" type="search" placeholder="Filter tag or message" aria-label="Filter tag or message">
            <button id="sim-logcat-pause" type="button" aria-pressed="false">Pause</button>
            <button id="sim-logcat-clear" type="button" title="Clear what is shown">Clear</button>
            <span id="sim-logcat-status" class="muted"></span>
          </div>
          <div id="sim-logcat-rows" class="logcat-rows" role="log" aria-live="off"></div>
        </div>
      </section>
      <section id="sim-pane-inspect" class="pane" role="tabpanel" aria-labelledby="sim-tab-inspect" hidden>
        <div class="inspect-bar"><span id="sim-inspect-mode" class="seg" role="group" aria-label="Tree" hidden><button id="sim-inspect-views" type="button" aria-pressed="true">Views</button><button id="sim-inspect-compose" type="button" aria-pressed="false">Compose</button><button id="sim-inspect-layout-mode" type="button" aria-pressed="false">Layout</button><button id="sim-inspect-heat-mode" type="button" aria-pressed="false" title="Where the app recomposes, as a heat map">Recompose</button><button id="sim-inspect-theme-mode" type="button" aria-pressed="false">Theme</button></span><select id="sim-inspect-device" aria-label="Device"></select><button id="sim-inspect-refresh" type="button">Refresh</button><label class="check"><input id="sim-inspect-pick" type="checkbox"> Pick on screen</label></div>
        <div id="sim-inspect-compose-bar" class="inspect-bar" hidden><label class="check" title="Count each composable's compositions from now on"><input id="sim-inspect-count" type="checkbox"> Count recompositions</label><label class="check" title="Show the composables of Compose and other libraries"><input id="sim-inspect-lib" type="checkbox"> Library composables</label><span id="sim-inspect-note" class="muted note"></span></div>
        <div id="sim-inspect-heat-bar" class="inspect-bar" hidden><label class="check" title="Count each composable's recompositions from now on, as the app runs"><input id="sim-inspect-record" type="checkbox"> Record</label><button id="sim-inspect-heat-reset" type="button" title="Start the counts again from zero">Reset</button><label class="check" title="Colour the screen by how often each part recomposed"><input id="sim-inspect-heat-show" type="checkbox" checked> Heat map</label><span id="sim-inspect-heat-note" class="muted note"></span></div>
        <div id="sim-inspect-tree" class="tree" role="tree" aria-label="View hierarchy"><p class="muted empty">Refresh to read what is on screen, then hover a row to see it on the device.</p></div>
        <div id="sim-inspect-theme" class="theme" aria-label="Theme" hidden></div>
        <dl id="sim-inspect-node" class="details node" hidden></dl>
      </section>
      <section id="sim-pane-app" class="pane" role="tabpanel" aria-labelledby="sim-tab-app" hidden>
        <div class="inspect-bar"><select id="sim-app-device" aria-label="Device"></select></div>
        <div id="sim-app" class="app-tools"></div>
      </section>
      <section id="sim-pane-storage" class="pane" role="tabpanel" aria-labelledby="sim-tab-storage" hidden>
        <div class="inspect-bar"><select id="sim-storage-device" aria-label="Device"></select><select id="sim-storage-store" aria-label="Store"></select><button id="sim-storage-refresh" type="button">Refresh</button><span id="sim-storage-status" class="muted note"></span></div>
        <div id="sim-storage" class="storage"><p class="muted empty">The app's SharedPreferences, DataStore files and SQLite databases. Refresh to read them.</p></div>
      </section>
      <section id="sim-pane-events" class="pane" role="tabpanel" aria-labelledby="sim-tab-events" hidden>
        <ol id="sim-log" class="log"></ol>
      </section>
    </aside>
  </div>
  <p id="sim-message" class="message" role="status" hidden></p>
  <div id="sim-menu" class="menu floating" role="menu" hidden></div>
  <dialog id="sim-palette" class="palette" aria-label="Commands"><input id="sim-palette-input" type="text" placeholder="Type a command…" aria-label="Command" autocomplete="off"><ul id="sim-palette-list" role="listbox"></ul></dialog>
  <dialog id="sim-keys" class="keys-help" aria-labelledby="sim-keys-title"><h2 id="sim-keys-title">Keyboard and mouse</h2><div id="sim-keys-body"></div><form method="dialog"><button class="primary">Close</button></form></dialog>
  <dialog id="sim-handoff" class="handoff" aria-labelledby="sim-handoff-title"><h2 id="sim-handoff-title">Continue on desktop</h2><div id="sim-handoff-body"></div><form method="dialog"><button id="sim-handoff-close">Close</button></form></dialog>
  <dialog id="sim-share" class="handoff" aria-labelledby="sim-share-title"><h2 id="sim-share-title">Share with an agent</h2><div id="sim-share-body"></div><form method="dialog"><button id="sim-share-close">Close</button></form></dialog>
  <dialog id="sim-watching" class="handoff" aria-labelledby="sim-watching-title"><h2 id="sim-watching-title">Share a view-only link</h2><div id="sim-watching-body"></div><form method="dialog"><button id="sim-watching-close">Close</button></form></dialog>
</main>
<script type="application/json" id="sim-config">$config</script>
<script src="${SimulatorWebAssets.url("gestures.js")}"></script>
<script src="${SimulatorWebAssets.url("marks.js")}"></script>
<script src="${SimulatorWebAssets.url("video.js")}"></script>
<script src="${SimulatorWebAssets.url("viewer.js")}"></script>"""
}

/**
 * The page a view-only link opens (`watch.js`): a session's screens and nothing to control them
 * with. [signIn] is set for a visitor who has to sign in first; the script keeps the link's token
 * across it, as a fragment is not sent along.
 */
internal fun simulatorWatchBody(signIn: SimulatorSignIn?): String {
  val gate =
    signIn?.let {
      """<p id="watch-signin" class="message">Sign in to watch this session. """ +
        """<a class="button primary" href="${html(it.startPath)}?return=%2Fwatch">${html(it.label)}</a></p>"""
    } ?: ""
  return """
<main class="sim page watching">
  <header class="bar topbar">
    <div class="ident"><strong id="watch-title">Shared session</strong>
      <span id="watch-live" class="live-pill" hidden><i aria-hidden="true"></i><span>Live</span></span>
      <span class="view-only">View only</span>
    </div>
  </header>
  $gate
  <p id="watch-message" class="message" role="status" hidden></p>
  <section id="watch-devices" class="devices" aria-label="Devices"></section>
</main>
<script src="${SimulatorWebAssets.url("marks.js")}"></script>
<script src="${SimulatorWebAssets.url("video.js")}"></script>
<script src="${SimulatorWebAssets.url("watch.js")}"></script>"""
}

private const val ICON_CAMERA =
  """<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 4.5h2.2l1.1-1.5h4.4l1.1 1.5h2.2a1 1 0 0 1 1 1v6.5a1 1 0 0 1-1 1h-11a1 1 0 0 1-1-1V5.5a1 1 0 0 1 1-1Z" fill="none" stroke="currentColor" stroke-width="1.3" stroke-linejoin="round"/><circle cx="8" cy="8.6" r="2.4" fill="none" stroke="currentColor" stroke-width="1.3"/></svg>"""
// A globe: the network, for the operator's prompt to let an app reach a host.
private const val ICON_GLOBE =
  """<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="6" fill="none" stroke="currentColor" stroke-width="1.3"/><path d="M2 8h12M8 2c1.8 1.7 2.6 3.7 2.6 6S9.8 12.3 8 14C6.2 12.3 5.4 10.3 5.4 8S6.2 3.7 8 2Z" fill="none" stroke="currentColor" stroke-width="1.3"/></svg>"""
private const val ICON_MIC =
  """<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><rect x="5.8" y="1.8" width="4.4" height="8" rx="2.2" fill="none" stroke="currentColor" stroke-width="1.3"/><path d="M3.6 7.6a4.4 4.4 0 0 0 8.8 0M8 12v2.2" fill="none" stroke="currentColor" stroke-width="1.3" stroke-linecap="round"/></svg>"""
private const val ICON_CARET =
  """<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><path d="m4.5 6.5 3.5 3.5 3.5-3.5" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>"""
// Two pointers on one screen: a person's and an agent's.
private const val ICON_AGENT =
  """<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 2.5 6 11l1.3-3.7L11 6Z" fill="none" stroke="currentColor" stroke-width="1.3" stroke-linejoin="round"/><path d="m9 9 1.7 4.6.8-2.1 2.1-.8Z" fill="currentColor" stroke="currentColor" stroke-width="1.2" stroke-linejoin="round"/></svg>"""
// An eye: people who only watch.
private const val ICON_WATCH =
  """<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><path d="M1.6 8S4 3.8 8 3.8 14.4 8 14.4 8 12 12.2 8 12.2 1.6 8 1.6 8Z" fill="none" stroke="currentColor" stroke-width="1.3" stroke-linejoin="round"/><circle cx="8" cy="8" r="2" fill="none" stroke="currentColor" stroke-width="1.3"/></svg>"""
private const val ICON_DESKTOP =
  """<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><rect x="1.8" y="2.5" width="12.4" height="8.5" rx="1" fill="none" stroke="currentColor" stroke-width="1.4"/><path d="M6 13.8h4M8 11v2.8" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/></svg>"""
private const val ICON_FULL =
  """<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><path d="M2.5 6V2.5H6M10 2.5h3.5V6M13.5 10v3.5H10M6 13.5H2.5V10" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>"""
private const val ICON_MORE =
  """<svg class="ico" viewBox="0 0 16 16" aria-hidden="true"><circle cx="3.5" cy="8" r="1.3" fill="currentColor"/><circle cx="8" cy="8" r="1.3" fill="currentColor"/><circle cx="12.5" cy="8" r="1.3" fill="currentColor"/></svg>"""

/**
 * What a build is, under the bar on `/b/{id}`: its PR (title and link) or branch, the commit, who
 * published it and when, its workflow run, and when it expires.
 */
internal fun simulatorBuildBanner(build: SimulatorBuildRecord, now: Long): String {
  fun link(href: String, text: String) =
    """<a href="${html(href)}" target="_blank" rel="noopener">${html(text)}</a>"""
  val what =
    when {
      build.pr != null -> {
        val pr = link(build.prUrl()!!, "${build.project}#${build.pr}")
        val title = build.prTitle?.let { """ <span class="build-title">${html(it)}</span>""" }
        "Pull request $pr" + title.orEmpty()
      }
      build.branch != null ->
        "Branch " + link("https://github.com/${build.project}/tree/${build.branch}", build.branch)
      else -> html(build.project)
    }
  val facts = buildList {
    build.variant?.let { add("variant ${html(it)}") }
    build.commitUrl()?.let { add("commit " + link(it, build.shortSha()!!)) }
    add(
      "published by " +
        link("https://github.com/${build.publisher}", "@${build.publisher}") +
        " " +
        html(ago(now - build.createdAtEpochMillis)),
    )
    build.runUrl?.let { add(link(it, "workflow run")) }
    add(html(build.modes.joinToString(" + ")))
    add("%.1f MB".format(build.totalBytes / (1024.0 * 1024.0)))
    add(
      "sha256 <code>${html(build.archiveSha256.take(12))}</code>",
    )
    add(
      """expires <time datetime="${java.time.Instant.ofEpochMilli(build.expiresAtEpochMillis)}">""" +
        html(until(build.expiresAtEpochMillis - now)) +
        "</time>",
    )
  }
  return """<section class="build-info" aria-label="Build"><p class="build-what">$what</p>""" +
    """<p class="muted build-facts">${facts.joinToString(" · ")}</p></section>"""
}

/** [millis] in the past, roughly: `just now`, `5 minutes ago`, `3 hours ago`, `2 days ago`. */
internal fun ago(millis: Long): String {
  val minutes = millis / 60_000L
  return when {
    minutes < 1 -> "just now"
    minutes < 60 -> plural(minutes, "minute") + " ago"
    minutes < 48 * 60 -> plural(minutes / 60, "hour") + " ago"
    else -> plural(minutes / (24 * 60), "day") + " ago"
  }
}

/** [millis] ahead, roughly: `in 40 minutes`, `in 5 hours`, `in 9 days`. */
internal fun until(millis: Long): String {
  val minutes = millis / 60_000L
  return when {
    minutes < 1 -> "now"
    minutes < 60 -> "in " + plural(minutes, "minute")
    minutes < 48 * 60 -> "in " + plural(minutes / 60, "hour")
    else -> "in " + plural(minutes / (24 * 60), "day")
  }
}

private fun plural(n: Long, unit: String) = if (n == 1L) "1 $unit" else "$n ${unit}s"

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
        """<a class="button primary" href="${html(signIn.startPath)}?return=%2F">${html(signIn.label)}</a>"""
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
  return simulatorFilterBar(apps) +
    """<div id="sim-repos">$favourites$sections</div>""" +
    """<p id="sim-filter-none" class="message" hidden>No apps match these filters.</p>""" +
    """<script src="${SimulatorWebAssets.url("favourites.js")}"></script>""" +
    """<script src="${SimulatorWebAssets.url("filters.js")}"></script>""" +
    """<script src="${SimulatorWebAssets.url("start.js")}"></script>"""
}

/**
 * An app's startup screen on its first device (the phone, else the watch, else the one it has),
 * with a badge in the corner for each other device it runs on: that device's own startup screen
 * once a session has taken one, else the device's icon. A placeholder shaped like the first device
 * stands in for its screen until a session has booted it.
 *
 * Each display is a link that starts the app on it straight away, and says so while it is pointed
 * at or focused ([simulatorStartCue]). The watch beside a phone starts the two of them, paired, or
 * the watch alone while Shift is held (`start.js`, by its `data-solo`). [focusable] is false where
 * other controls already start each mode.
 */
private fun simulatorThumb(
  app: SimulatorAppSummaryV1,
  taken: Map<String, Long>,
  focusable: Boolean = true,
): String {
  fun start(mode: String, display: String): String {
    val tab = if (focusable) "" else """ tabindex="-1""""
    if (mode !in app.modes) return """<span class="run">$display</span>"""
    val solo =
      if (mode != "paired" || "watch" !in app.modes) ""
      else
        """ data-solo="watch" data-solo-label="${html(simulatorStartLabel(app, "watch"))}" """ +
          """data-paired-label="${html(simulatorStartLabel(app, mode))}""""
    return """<a class="run" data-mode="${html(mode)}"$solo href="${simulatorStartPath(app, mode)}" """ +
      """aria-label="${html(simulatorStartLabel(app, mode))}"$tab>$display""" +
      """${simulatorStartCue(mode, alone = solo.isNotEmpty())}</a>"""
  }
  fun img(device: String, cls: String) =
    """<img class="$cls $device" loading="lazy" alt="" """ +
      """src="/simulator/${html(app.appId)}/startup/$device.png?t=${taken.getValue(device)}">"""
  val runsOn = simulatorRunsOn(app)
  val primary =
    when {
      "phone" in runsOn -> "phone"
      "watch" in runsOn -> "watch"
      else -> runsOn.firstOrNull { it in taken } ?: runsOn.firstOrNull() ?: "phone"
    }
  val screen =
    if (primary in taken) img(primary, "shot")
    else """<span class="shot $primary none">${html(app.label.take(1).uppercase())}</span>"""
  val main = start(primary, screen)
  val badges =
    runsOn
      .filter { it != primary && it in SIMULATOR_BADGE_DEVICES }
      .joinToString("") { d ->
        val pairs = d == "watch" && primary == "phone" && "paired" in app.modes
        start(
          if (pairs) "paired" else d,
          if (d in taken) img(d, "badge")
          else """<span class="badge $d icon">${SIMULATOR_MODE_ICONS[d].orEmpty()}</span>""",
        )
      }
  val corner = if (badges.isEmpty()) "" else """<span class="badges">$badges</span>"""
  return """<span class="thumb $primary">$main$corner</span>"""
}

/** The app's page, starting a session on [mode] as it opens. */
private fun simulatorStartPath(app: SimulatorAppSummaryV1, mode: String): String =
  "/simulator/${html(app.appId)}?mode=${html(mode)}&amp;run=1"

/** What a link that starts [app] on [mode] is called to a screen reader. */
private fun simulatorStartLabel(app: SimulatorAppSummaryV1, mode: String): String =
  "Start ${app.label} on " +
    if (mode == "paired") "phone and watch, paired" else simulatorDeviceName(mode)

/**
 * What pointing at a start link shows: a play button over the display, and what it starts. With
 * [alone], also that Shift starts the watch alone, and what it says while Shift is held.
 */
private fun simulatorStartCue(mode: String, alone: Boolean): String =
  """<span class="play" aria-hidden="true"><svg viewBox="0 0 20 20"><path d="M6 3.5v13l11-6.5z" """ +
    """fill="currentColor"/></svg></span>""" +
    if (alone) {
      simulatorStartTip(mode, hint = "Shift: watch only") + simulatorStartTip("watch", "solo-tip")
    } else simulatorStartTip(mode)

private fun simulatorStartTip(mode: String, cls: String = "", hint: String? = null): String {
  val what = if (mode == "paired") "phone + watch" else simulatorDeviceName(mode)
  val classes = listOf("start-tip", cls).filter { it.isNotEmpty() }.joinToString(" ")
  val small = hint?.let { "<small>${html(it)}</small>" }.orEmpty()
  return """<span class="$classes" aria-hidden="true">Start ${html(what)}$small</span>"""
}

/** A device mode's name inside a sentence: "phone", but "TV", "XR" and "Quest" as they are. */
private fun simulatorDeviceName(mode: String): String =
  (SIMULATOR_MODE_BUTTONS[mode] ?: mode).let {
    if (mode in setOf("tv", "xr", "quest")) it else it.lowercase()
  }

/** The devices [app] runs on, in [SimulatorDevice] order: its APKs' and its modes'. */
private fun simulatorRunsOn(app: SimulatorAppSummaryV1): List<String> =
  SimulatorDevice.entries
    .map { it.id }
    .filter { d ->
      d in app.packages ||
        app.modes.any { m -> SimulatorMode.of(m)?.devices?.any { it.id == d } == true }
    }

/**
 * What the index's filters ([simulatorFilterBar], `filters.js`) match an app tile or item by:
 * `data-search`, its lower-case name, id, description, repository and packages; `data-frameworks`,
 * its APKs' frameworks; and `data-devices`, the devices it runs on.
 */
private fun simulatorFilterAttributes(app: SimulatorAppSummaryV1): String {
  val search =
    (listOf(app.label, app.appId, app.description.orEmpty(), app.repository.orEmpty()) +
        app.packages.values)
      .filter { it.isNotEmpty() }
      .joinToString(" ")
      .lowercase()
  return """ data-search="${html(search)}" data-frameworks="${html(app.frameworks.joinToString(" "))}" """ +
    """data-devices="${html(simulatorRunsOn(app).joinToString(" "))}""""
}

/** The framework filter's chip labels, by [SimulatorAppRegistry.frameworkOf]'s names. */
private val SIMULATOR_FRAMEWORK_LABELS =
  mapOf(
    "compose" to "Compose",
    "views" to "Views",
    "flutter" to "Flutter",
    "react-native" to "React Native",
    "unity" to "Unity",
    "watch-face" to "Watch face",
  )

/**
 * The index's quick filters, above the repositories: a text search, then a chip for each app
 * framework and each form factor that at least one of [apps] has, so a filter never matches
 * nothing. `filters.js` applies them and keeps them in the URL (`?q=`, `?framework=`, `?device=`).
 * Shown only with more than one app.
 */
private fun simulatorFilterBar(apps: List<SimulatorAppSummaryV1>): String {
  if (apps.size < 2) return ""
  fun chips(key: String, label: String, values: List<Pair<String, String>>): String =
    if (values.size < 2) ""
    else
      values.joinToString(
        "",
        """<span class="chips" role="group" aria-label="${html(label)}" data-filter="$key">""",
        "</span>",
      ) { (value, text) ->
        """<button type="button" class="chip" aria-pressed="false" data-value="${html(value)}">""" +
          """${html(text)}</button>"""
      }
  val frameworks =
    SimulatorAppRegistry.FRAMEWORKS.filter { f -> apps.any { f in it.frameworks } }
      .map { it to (SIMULATOR_FRAMEWORK_LABELS[it] ?: it) }
  val devices =
    SimulatorDevice.entries
      .map { it.id }
      .filter { d -> apps.any { d in simulatorRunsOn(it) } }
      .map { it to (SIMULATOR_MODE_BUTTONS[it] ?: it) }
  return """<form id="sim-filters" class="filters" role="search" onsubmit="return false">""" +
    """<input type="search" name="q" placeholder="Search apps" aria-label="Search apps" """ +
    """autocomplete="off">""" +
    chips("framework", "Framework", frameworks) +
    chips("device", "Form factor", devices) +
    """<span class="muted count" aria-live="polite"></span></form>"""
}

/** The devices an app's thumbnail marks with a corner badge when it also runs on them. */
private val SIMULATOR_BADGE_DEVICES = setOf("watch", "tv", "car", "glimmer", "xr")

/**
 * One app in a collapsed repository's row: its startup screens, which start it ([simulatorThumb]),
 * and its name, linked to its page without starting anything.
 */
private fun simulatorAppTile(app: SimulatorAppSummaryV1, taken: Map<String, Long>): String =
  """<li class="tile" data-app="${html(app.appId)}"${simulatorFilterAttributes(app)}>""" +
    """${simulatorThumb(app, taken)}<a class="tname" href="/simulator/${html(app.appId)}" """ +
    """title="${html(app.description ?: app.label)}">${html(app.label)}</a>${simulatorAppStar(app)}</li>"""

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
      val icon = SIMULATOR_MODE_ICONS[mode] ?: html(SIMULATOR_MODE_BUTTONS[mode] ?: mode)
      """<a class="button icon" href="${simulatorStartPath(app, mode)}" """ +
        """aria-label="${html(simulatorStartLabel(app, mode))}">$icon${simulatorStartTip(mode)}</a>"""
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
  return """<li class="app" data-app="${html(app.appId)}"${simulatorFilterAttributes(app)}><span class="thumb-link">""" +
    """${simulatorThumb(app, taken, focusable = false)}</span><div class="body"><div class="head">""" +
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
  // A side view: cabin with its window split, body, and two wheels.
  fun car() =
    """<path d="M4.3 14H2.6v-3.1a1 1 0 0 1 .7-1L5.6 9.2l2-2.6A1.6 1.6 0 0 1 8.9 6h3.8a1.6 1.6 0 0 1 """ +
      """1.2.5L16.4 9.3l.9.3a1 1 0 0 1 .7.9V14h-1.7M7.7 14h4.6" fill="none" stroke="currentColor" """ +
      """stroke-width="1.5" stroke-linejoin="round" stroke-linecap="round"/>""" +
      """<path d="M5.6 9.3h10.8M10.6 6.2v3.1" fill="none" stroke="currentColor" stroke-width="1.2" """ +
      """stroke-linecap="round"/>""" +
      """<circle cx="6" cy="14" r="1.7" fill="none" stroke="currentColor" stroke-width="1.5"/>""" +
      """<circle cx="14" cy="14" r="1.7" fill="none" stroke="currentColor" stroke-width="1.5"/>"""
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
internal fun jsString(text: String): String = JsonPrimitive(text).toString().replace("<", "\\u003c")

internal fun html(text: String): String =
  text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
