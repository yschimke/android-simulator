package ee.schimke.composeai.cli.simulator.desktop

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Sends a control-channel command to the simulator; completes with its result, or its error. */
internal fun interface DeviceLink {
  fun send(command: JsonObject): CompletableFuture<JsonObject>
}

/**
 * The desktop shell's answers to what the app asks of the system, done on the host instead of
 * reported to an agent:
 * - **`handoff`**, an intent only a system app handles: an `http(s)` link opens in the host's
 *   browser (after asking once, per [links]), `mailto:` in its mail client, shared text goes onto
 *   the host's clipboard, and a shared file can be saved where the person chooses;
 * - **`pick`**, the documents and photo pickers: the host's open dialog, whose files are copied
 *   into the device's `/sdcard/Download` as `pick` does with host files; for `CREATE_DOCUMENT` its
 *   save dialog, and the document the app then writes is copied to the chosen file each time it
 *   changes ([mirrors]);
 * - **`clipboard`**: the app's clip goes onto the host's clipboard, and the host's comes to the app
 *   when the window gains focus or before a paste ([syncClipboard]);
 * - **`camera`**, the app streaming from a camera: the person is asked (once a session) whether it
 *   may use this computer's camera, which then films for it until the app stops, or else it sees
 *   the simulator's own scene;
 * - **`microphone`**, the app recording: likewise, with this computer's microphone, or silence.
 *
 * Events are handled one at a time on a thread of the broker's own, so a dialog waiting for the
 * person never holds up the simulator's output.
 */
internal class DesktopBroker(
  private val host: DesktopHost,
  private val device: DeviceLink,
  /** `ask` (once a session), `open`, or `block`: what an http(s) link from the app does. */
  private val links: String = "ask",
  private val appName: () -> String = { "The app" },
  /**
   * Where a host file the person picked goes before the app gets it: as it is, or (a sandboxed
   * simulator, which cannot read the host's files) a copy in the directory the shell shares with
   * it.
   */
  private val stage: (File) -> File = { it },
  /**
   * Copies a file of the app's (a shared or saved document, in the app's storage) to the host: as
   * it is, or (a sandboxed app, which could have made it a link to anything) through a reader in
   * the app's sandbox.
   */
  private val copyOut: (source: File, target: File) -> Unit = ::copyAtomically,
  /** This computer's camera, for an app that films and a person who said it may. */
  private val camera: HostCamera = FfmpegCamera,
  /** This computer's microphone, for an app that records and a person who said it may. */
  private val microphone: HostMicrophone = FfmpegMicrophone,
) : AutoCloseable {

  private val worker = Executors.newSingleThreadExecutor { r ->
    Thread(r, "desktop-broker").apply { isDaemon = true }
  }
  private val mirrorTimer = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "desktop-mirror").apply { isDaemon = true }
  }

  /** A device document the app writes, and the host file it is copied to. */
  class Mirror(val source: File, val target: File) {
    @Volatile var copiedStamp: Pair<Long, Long>? = null
  }

  val mirrors = ConcurrentHashMap<File, Mirror>()

  @Volatile private var linksAllowed = links == "open"
  /** The last text that crossed the clipboard either way, so it does not echo back. */
  @Volatile private var lastClip: String? = null

  init {
    mirrorTimer.scheduleWithFixedDelay(
      { runCatching { syncMirrors() } },
      MIRROR_INTERVAL_MS,
      MIRROR_INTERVAL_MS,
      TimeUnit.MILLISECONDS,
    )
  }

  /** An event from the simulator; true when it is one the broker takes. */
  fun onEvent(event: JsonObject): Boolean {
    val handler: (JsonObject) -> Unit =
      when (event.string("event")) {
        HANDOFF -> ::handoff
        PICK -> ::pick
        CLIPBOARD -> ::clipboard
        CAMERA -> ::camera
        MICROPHONE -> ::microphone
        else -> return false
      }
    worker.execute { runCatching { handler(event) }.onFailure { host.notice("${it.message}") } }
    return true
  }

  /**
   * The host's clipboard text, if it changed, becomes the app's: when the window gains focus, and
   * before a paste. Completes once the app has it.
   */
  fun syncClipboard(): CompletableFuture<Unit> =
    CompletableFuture.supplyAsync(
      {
        val text = host.clipboardText()
        if (text != null && text != lastClip) {
          lastClip = text
          device
            .send(
              buildJsonObject {
                put("cmd", "clipboard")
                put("text", text)
                put("label", "desktop")
              },
            )
            .get(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
        Unit
      },
      worker,
    )

  /** Waits for the events taken so far to be handled (tests; the shell's close). */
  fun drain(timeoutMs: Long = 5_000) {
    worker.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
  }

  private fun handoff(event: JsonObject) {
    // The phone's share sheet is drawn in the window and waits for a person there: what they pick
    // is a handoff of its own (a stand-in's SEND), shared then; Copy reaches the host's clipboard.
    if (event["sheet"]?.jsonPrimitive?.booleanOrNull == true) return
    val intent = event["intent"] as? JsonObject
    val action = intent?.string("action") ?: event.string("action")
    val data = intent?.string("data")
    val scheme = data?.substringBefore(':', "")?.lowercase()
    when {
      (action == ACTION_VIEW || action == null) && (scheme == "http" || scheme == "https") ->
        openLink(URI(data))
      scheme == "mailto" -> {
        if (!host.mail(URI(data))) host.notice("No mail client to open $data")
        else host.notice("Opened $data in your mail client")
      }
      scheme == "tel" || scheme == "sms" || scheme == "smsto" -> {
        val number = data.substringAfter(':')
        host.setClipboardText(number)
        lastClip = number
        host.notice("${appName()} wanted to call or message $number: copied to the clipboard")
      }
      action == ACTION_SEND || action == ACTION_SEND_MULTIPLE || action == ACTION_CHOOSER ->
        share(event)
      else -> host.notice("${appName()} handed off ${action ?: "an intent"} ${data ?: ""}".trim())
    }
  }

  private fun openLink(uri: URI) {
    if (links == "block") {
      host.notice("Blocked a link to ${uri.host}")
      return
    }
    if (!linksAllowed) {
      if (!host.confirm("Open link", "${appName()} wants to open $uri in your browser.")) {
        host.notice("Did not open $uri")
        return
      }
      // Asked once a session: a link the person allowed means they expect the next.
      linksAllowed = true
    }
    if (host.browse(uri)) host.notice("Opened $uri in your browser")
    else host.notice("No browser to open $uri")
  }

  private fun share(event: JsonObject) {
    val text = event.string("text")
    val files =
      (event["files"] as? JsonArray).orEmpty().mapNotNull {
        (it as? JsonObject)?.string("hostPath")?.let(::File)
      }
    if (files.isNotEmpty()) {
      for (file in files) {
        val target = host.chooseSaveFile("Save shared file", file.name) ?: continue
        copyOut(file, target)
        host.notice("Saved ${target.name}")
      }
      return
    }
    if (text != null) {
      host.setClipboardText(text)
      lastClip = text
      host.notice("Shared text copied to the clipboard")
    }
  }

  private fun pick(event: JsonObject) {
    if (event["waiting"]?.jsonPrimitive?.booleanOrNull != true) return
    val id = event["id"]?.jsonPrimitive?.intOrNull ?: return
    val kind = event.string("kind")
    val title = event.string("title")
    val answer =
      when (kind) {
        "open",
        "media",
        "camera" -> {
          val multiple = event["multiple"]?.jsonPrimitive?.booleanOrNull == true && kind != "camera"
          val files =
            host.chooseFiles(if (kind == "open") "Open" else "Choose an image", multiple).filter {
              it.isFile
            }
          if (files.isEmpty()) cancel(id)
          else
            buildJsonObject {
              put("cmd", "pick")
              put("answer", id)
              putJsonArray("files") { files.forEach { add(JsonPrimitive(stage(it).absolutePath)) } }
            }
        }
        "create" -> {
          val target = host.chooseSaveFile("Save", title ?: "Untitled")
          if (target == null) cancel(id)
          else {
            val reply =
              device
                .send(
                  buildJsonObject {
                    put("cmd", "pick")
                    put("answer", id)
                  },
                )
                .get(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            reply.string("hostPath")?.let { source ->
              mirrors[File(source)] = Mirror(File(source), target)
              host.notice("${target.name} will be saved as the app writes it")
            }
            return
          }
        }
        // A folder grant stays in the device's own storage: the app gets /sdcard/Download.
        "tree" ->
          buildJsonObject {
            put("cmd", "pick")
            put("answer", id)
          }
        else -> cancel(id)
      }
    device.send(answer).get(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
  }

  /** Whether the person let the app use this computer's camera; null until asked. */
  @Volatile private var cameraAllowed: Boolean? = null
  private val filmingLock = Any()
  private var filming: AutoCloseable? = null
  /** Which capture [filming] is: an earlier one's end must not clear a later one. */
  private var filmingId = 0
  private val frameInFlight = java.util.concurrent.atomic.AtomicBoolean()

  private fun camera(event: JsonObject) {
    when (event.string("state")) {
      "open" -> {
        synchronized(filmingLock) { if (filming != null) return }
        val allowed =
          cameraAllowed
            ?: host
              .confirm(
                "Camera",
                "${appName()} wants to use the camera. Use this computer's camera? " +
                  "If not, it sees a test card.",
              )
              .also { cameraAllowed = it }
        if (!allowed) return
        val id = synchronized(filmingLock) { ++filmingId }
        val opened =
          try {
            camera.open(event.string("facing") ?: "back", ::sendFrame) { why ->
              filmingEnded(id, why)
            }
          } catch (e: Exception) {
            cameraAllowed = false
            host.notice("Could not use your camera (${e.message}): ${appName()} sees a test card")
            return
          }
        val ended =
          synchronized(filmingLock) {
            // Ended already, before it was kept: nothing to keep.
            if (filmingId == id) filming = opened
            filmingId != id
          }
        if (ended) return
        host.notice("${appName()} is using your camera")
      }
      "closed" -> stopFilming()
    }
  }

  /** A frame from the camera, unless the last is still on its way: the app wants the newest. */
  private fun sendFrame(jpeg: ByteArray) {
    if (!frameInFlight.compareAndSet(false, true)) return
    val command = buildJsonObject {
      put("cmd", "camera")
      put(
        "frame",
        buildJsonObject { put("base64", java.util.Base64.getEncoder().encodeToString(jpeg)) },
      )
    }
    runCatching { device.send(command).whenComplete { _, _ -> frameInFlight.set(false) } }
      .onFailure { frameInFlight.set(false) }
  }

  private fun filmingEnded(id: Int, why: String?) {
    synchronized(filmingLock) {
      // An earlier capture's end, after a later one started.
      if (filmingId != id) return
      filming = null
      filmingId++
    }
    if (why != null) {
      host.notice("Your camera stopped: $why")
      endLive()
    }
  }

  private fun stopFilming() {
    val was =
      synchronized(filmingLock) {
        filming.also {
          filming = null
          filmingId++
        }
      } ?: return
    runCatching { was.close() }
    endLive()
  }

  /** The device back to its own scene. */
  private fun endLive() {
    runCatching {
      device.send(
        buildJsonObject {
          put("cmd", "camera")
          put("live", false)
        },
      )
    }
  }

  /** Whether the person let the app use this computer's microphone; null until asked. */
  @Volatile private var microphoneAllowed: Boolean? = null
  private var recording: AutoCloseable? = null
  /** Which recording [recording] is: an earlier one's end must not clear a later one. */
  private var recordingId = 0

  private fun microphone(event: JsonObject) {
    when (event.string("state")) {
      "open" -> {
        synchronized(filmingLock) { if (recording != null) return }
        val allowed =
          microphoneAllowed
            ?: host
              .confirm(
                "Microphone",
                "${appName()} wants to record sound. Use this computer's microphone? " +
                  "If not, it hears silence.",
              )
              .also { microphoneAllowed = it }
        if (!allowed) return
        val id = synchronized(filmingLock) { ++recordingId }
        val opened =
          try {
            microphone.open(::sendSamples) { why -> recordingEnded(id, why) }
          } catch (e: Exception) {
            microphoneAllowed = false
            host.notice("Could not use your microphone (${e.message}): ${appName()} hears silence")
            return
          }
        val ended =
          synchronized(filmingLock) {
            if (recordingId == id) recording = opened
            recordingId != id
          }
        if (ended) return
        host.notice("${appName()} is using your microphone")
      }
      "closed" -> stopRecording()
    }
  }

  /** Sound from the microphone: every chunk, in order, as the app hears it. */
  private fun sendSamples(pcm: ByteArray) {
    runCatching {
      device.send(
        buildJsonObject {
          put("cmd", "microphone")
          put("rate", FfmpegMicrophone.RATE)
          put(
            "samples",
            buildJsonObject { put("base64", java.util.Base64.getEncoder().encodeToString(pcm)) },
          )
        },
      )
    }
  }

  private fun recordingEnded(id: Int, why: String?) {
    synchronized(filmingLock) {
      if (recordingId != id) return
      recording = null
      recordingId++
    }
    if (why != null) {
      host.notice("Your microphone stopped: $why")
      endMicrophone()
    }
  }

  private fun stopRecording() {
    val was =
      synchronized(filmingLock) {
        recording.also {
          recording = null
          recordingId++
        }
      } ?: return
    runCatching { was.close() }
    endMicrophone()
  }

  private fun endMicrophone() {
    runCatching {
      device.send(
        buildJsonObject {
          put("cmd", "microphone")
          put("live", false)
        },
      )
    }
  }

  private fun clipboard(event: JsonObject) {
    val text = event.string("text") ?: return
    if (text == lastClip) return
    lastClip = text
    host.setClipboardText(text)
  }

  /** Copies each mirrored document that changed since its last copy. */
  fun syncMirrors() {
    for (mirror in mirrors.values) {
      val source = mirror.source
      // The link itself, if the app made one: never what it points to.
      val attributes = runCatching {
        java.nio.file.Files.readAttributes(
          source.toPath(),
          java.nio.file.attribute.BasicFileAttributes::class.java,
          java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
      }
        .getOrNull()
      if (attributes == null || !attributes.isRegularFile) continue
      val stamp = attributes.lastModifiedTime().toMillis() to attributes.size()
      if (stamp == mirror.copiedStamp) continue
      copyOut(source, mirror.target)
      mirror.copiedStamp = stamp
    }
  }

  override fun close() {
    runCatching { stopFilming() }
    runCatching { stopRecording() }
    runCatching { syncMirrors() }
    mirrorTimer.shutdownNow()
    worker.shutdownNow()
  }

  private fun cancel(id: Int) = buildJsonObject {
    put("cmd", "pick")
    put("answer", id)
    put("cancel", true)
  }

  companion object {
    private const val HANDOFF = "handoff"
    private const val PICK = "pick"
    private const val CLIPBOARD = "clipboard"
    private const val CAMERA = "camera"
    private const val MICROPHONE = "microphone"

    /** The events that [onEvent] takes: a session passes on no others. */
    val EVENTS = listOf(HANDOFF, PICK, CLIPBOARD, CAMERA, MICROPHONE)

    const val ACTION_VIEW = "android.intent.action.VIEW"
    const val ACTION_SEND = "android.intent.action.SEND"
    const val ACTION_SEND_MULTIPLE = "android.intent.action.SEND_MULTIPLE"
    const val ACTION_CHOOSER = "android.intent.action.CHOOSER"
    private const val COMMAND_TIMEOUT_MS = 30_000L
    const val MIRROR_INTERVAL_MS = 500L

    private fun JsonObject.string(key: String): String? =
      (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    /** Writes [target] whole or not at all: a reader never sees half a copy. */
    fun copyAtomically(source: File, target: File) {
      target.absoluteFile.parentFile?.mkdirs()
      val temp = File(target.absoluteFile.parentFile, ".${target.name}.part")
      Files.copy(source.toPath(), temp.toPath(), StandardCopyOption.REPLACE_EXISTING)
      Files.move(
        temp.toPath(),
        target.toPath(),
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE,
      )
    }
  }
}

private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()
