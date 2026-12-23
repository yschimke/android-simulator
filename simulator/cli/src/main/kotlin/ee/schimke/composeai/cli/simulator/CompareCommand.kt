package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.simulator.desktop.DesktopCommand
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * `android-simulator compare <app.apk> [--steps <steps.jsonl>] [--out <dir>] [--threshold F]
 * [--java <home>]`: runs the APK on both backends, this simulator (Robolectric) and the Android
 * CLI's `android apksim` (the real AOSP framework), with the same display, sends each step to both,
 * and after the launch and each step captures both screens and their UI text. Where they differ,
 * one of them is wrong: most often a Robolectric shadow, sometimes an apksim fake.
 *
 * It writes `<out>/report.json` and `<out>/index.html` (each step's two screenshots and their
 * difference) and exits 1 when any step differs: a command that succeeded on one backend only, text
 * on one screen only, or more than [threshold] of the pixels.
 */
internal class CompareCommand(private val args: List<String>) {

  fun run() {
    if (args.isEmpty() || "--help" in args || "-h" in args) {
      println(USAGE)
      return
    }
    val apk = File(args.first()).absoluteFile
    if (!apk.isFile) fail("no such APK: $apk")
    val rest = args.drop(1)
    val out = File(rest.flagValue("--out") ?: "compare-${apk.nameWithoutExtension}").absoluteFile
    out.mkdirs()
    val threshold = rest.flagValue("--threshold")?.toDoubleOrNull() ?: DEFAULT_THRESHOLD
    val steps =
      rest.flagValue("--steps")?.let { path ->
        File(path)
          .readLines()
          .map(String::trim)
          .filter { it.isNotEmpty() && !it.startsWith("#") }
          .map { line ->
            runCatching { Json.parseToJsonElement(line).jsonObject }
              .getOrElse { fail("--steps: not a JSON object: $line") }
          }
      } ?: emptyList()
    val launcher = DesktopCommand.launcherScript()?.path ?: "android-simulator"
    val aglose =
      when (val other = rest.flagValue("--with") ?: APKSIM) {
        APKSIM -> false
        AGLOSE -> true
        else -> fail("--with is $APKSIM or $AGLOSE, not $other")
      }
    val instance = ApksimCli.uniqueInstance("compare-${apk.nameWithoutExtension}")
    // aglose's apksim removes nothing by name: its bridge keeps to data slots of its own.
    val removeInstance = { if (!aglose) ApksimCli.removeInstance(instance) }

    // apksim first: it starts in about a second, and its display decides the simulator's.
    val apksim =
      Child(
        "apksim",
        if (aglose) listOf(launcher, "aglose-bridge", apk.path, "--fresh")
        else listOf(launcher, "apksim-bridge", apk.path, "--instance", instance, "--fresh"),
        File(out, "apksim.log"),
      )
    val apksimReady =
      apksim.ready.awaitOr("apksim") {
        apksim.close()
        removeInstance()
      }
    val qualifiers = qualifiersFor(apksimReady)
    System.err.println("compare: apksim ready; the simulator gets $qualifiers")
    val robolectric =
      Child(
        "robolectric",
        buildList {
          addAll(listOf(launcher, apk.path, "--control", "stdio", "--headless"))
          addAll(listOf("--qualifiers", qualifiers))
          addAll(listOf("--backend", LaunchTopology.ROBOLECTRIC))
          rest.flagValue("--java")?.let { addAll(listOf("--java", it)) }
        },
        File(out, "robolectric.log"),
      )
    robolectric.ready.awaitOr("the simulator") {
      robolectric.close()
      apksim.close()
      removeInstance()
    }
    val children = listOf(robolectric, apksim)
    val results = mutableListOf<JsonObject>()
    try {
      results += capture(0, null, children, out, threshold)
      steps.forEachIndexed { index, step ->
        results += capture(index + 1, step, children, out, threshold)
      }
    } finally {
      children.forEach(Child::close)
      removeInstance()
    }
    val differing = results.count {
      it["differs"]?.let { d -> (d as JsonPrimitive).booleanOrNull } == true
    }
    val report = buildJsonObject {
      put("apk", apk.path)
      put("qualifiers", qualifiers)
      put("threshold", threshold)
      put("differing", differing)
      put("steps", JsonArray(results))
    }
    File(out, "report.json").writeText(report.toString())
    File(out, "index.html").writeText(html(apk, results))
    for (result in results) {
      println(summaryLine(result))
    }
    println("compare: ${results.size} capture(s), $differing differing; ${File(out, "index.html")}")
    exitProcess(if (differing > 0) 1 else 0)
  }

  /** Sends [step] (none for the launch) to each backend, then captures both screens and texts. */
  private fun capture(
    index: Int,
    step: JsonObject?,
    children: List<Child>,
    out: File,
    threshold: Double,
  ): JsonObject {
    val label = step?.let { (it["cmd"] as? JsonPrimitive)?.contentOrNull } ?: "launch"
    val captureErrors = mutableListOf<String>()
    val replies = children.associate { child ->
      child.name to (step?.let { child.request(it, STEP_TIMEOUT_MS) } ?: Reply(true, null, null))
    }
    // After the launch too: a backend can be ready while its splash screen is still up.
    Thread.sleep(if (step == null) LAUNCH_SETTLE_MS else SETTLE_MS)
    val shots = children.associate { child ->
      val file = File(out, "%02d-%s-%s.png".format(index, label, child.name))
      val reply =
        child.request(
          buildJsonObject {
            put("cmd", "screenshot")
            put("path", file.path)
          },
          STEP_TIMEOUT_MS,
        )
      if (!reply.ok) captureErrors += "${child.name}: screenshot: ${reply.error}"
      child.name to file.takeIf { reply.ok && it.isFile }
    }
    // A hierarchy that could not be read is a failed comparison, not a screen with no text.
    val texts = children.associate { child ->
      val reply = child.request(buildJsonObject { put("cmd", "hierarchy") }, STEP_TIMEOUT_MS)
      if (!reply.ok || reply.result == null) {
        captureErrors += "${child.name}: hierarchy: ${reply.error ?: "no result"}"
      }
      child.name to (reply.result?.takeIf { reply.ok }?.let(::textsOf) ?: emptySet())
    }
    val hierarchiesRead = children.none { child ->
      captureErrors.any { it.startsWith("${child.name}: hierarchy:") }
    }
    val (a, b) = children.map { shots[it.name] }
    val pixels =
      if (a != null && b != null) {
        pixelDiff(a, b, File(out, "%02d-%s-diff.png".format(index, label)))
      } else null
    // Text on one screen only, when both hierarchies were read; otherwise unknown.
    val onlyRobolectric =
      if (hierarchiesRead) texts.getValue("robolectric") - texts.getValue("apksim") else emptySet()
    val onlyApksim =
      if (hierarchiesRead) texts.getValue("apksim") - texts.getValue("robolectric") else emptySet()
    val okDiffers = replies.values.map { it.ok }.distinct().size > 1
    val differs =
      okDiffers ||
        captureErrors.isNotEmpty() ||
        onlyRobolectric.isNotEmpty() ||
        onlyApksim.isNotEmpty() ||
        (pixels ?: 1.0) > threshold
    return buildJsonObject {
      put("index", index)
      put("label", label)
      step?.let { put("step", it) }
      for ((name, reply) in replies) {
        put(
          name,
          buildJsonObject {
            put("ok", reply.ok)
            reply.error?.let { put("error", it) }
            shots[name]?.let { put("screenshot", it.name) }
          },
        )
      }
      pixels?.let { put("pixelDiff", it) }
      if (captureErrors.isNotEmpty()) {
        put("captureErrors", buildJsonArray { captureErrors.forEach { add(JsonPrimitive(it)) } })
      }
      put(
        "textOnlyRobolectric",
        buildJsonArray { onlyRobolectric.sorted().forEach { add(JsonPrimitive(it)) } },
      )
      put(
        "textOnlyApksim",
        buildJsonArray { onlyApksim.sorted().forEach { add(JsonPrimitive(it)) } },
      )
      put("differs", differs)
    }
  }

  private fun summaryLine(result: JsonObject): String {
    fun str(key: String) = (result[key] as? JsonPrimitive)?.contentOrNull
    val pixels =
      str("pixelDiff")?.toDoubleOrNull()?.let { "%.1f%% pixels".format(it * 100) }
        ?: "no screenshot"
    val texts =
      listOf("textOnlyRobolectric" to "robolectric", "textOnlyApksim" to "apksim").mapNotNull {
        (key, who) ->
        (result[key] as? JsonArray)
          ?.takeIf { it.isNotEmpty() }
          ?.let { "${it.size} text(s) only on $who" }
      }
    val errors =
      listOf("robolectric", "apksim").mapNotNull { who ->
        (result[who] as? JsonObject)?.get("error")?.let { "$who: ${(it as JsonPrimitive).content}" }
      }
    val captureErrors =
      (result["captureErrors"] as? JsonArray)?.map { (it as JsonPrimitive).content }.orEmpty()
    val verdict = if (str("differs") == "true") "DIFFERS" else "same"
    return "${str("index")} ${str("label")}: $verdict ($pixels${(texts + errors + captureErrors).joinToString("") { "; $it" }})"
  }

  private fun html(apk: File, results: List<JsonObject>): String = buildString {
    append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>compare ${apk.name}</title>")
    append("<style>body{font-family:sans-serif;margin:16px}img{width:260px;border:1px solid #ccc}")
    append("td{vertical-align:top;padding:4px}.d{color:#b00}</style></head><body>")
    append("<h1>${esc(apk.name)}: simulator (Robolectric) vs apksim</h1><table>")
    append("<tr><th>step</th><th>robolectric</th><th>apksim</th><th>difference</th></tr>")
    for (result in results) {
      fun shot(who: String) =
        ((result[who] as? JsonObject)?.get("screenshot") as? JsonPrimitive)?.content
      val index = (result["index"] as JsonPrimitive).content.toInt()
      val label = (result["label"] as JsonPrimitive).content
      val diff = "%02d-%s-diff.png".format(index, label)
      val differs = (result["differs"] as JsonPrimitive).content == "true"
      append("<tr><td><b class=\"${if (differs) "d" else ""}\">$index ${esc(label)}</b><br>")
      result["step"]?.let { append("<code>${esc(it.toString())}</code><br>") }
      append("<pre>${esc(summaryLine(result))}</pre></td>")
      for (who in listOf("robolectric", "apksim")) {
        append("<td>${shot(who)?.let { "<img src=\"$it\">" } ?: "none"}</td>")
      }
      append("<td><img src=\"$diff\"></td></tr>")
    }
    append("</table></body></html>")
  }

  /** A backend's process on the control channel: its `ready`, and replies by request id. */
  private class Child(val name: String, command: List<String>, log: File) {
    val ready = CompletableFuture<JsonObject>()
    private val process = ProcessBuilder(command).redirectError(log).start()
    private val stdin: BufferedWriter = process.outputStream.bufferedWriter()
    private val pending = ConcurrentHashMap<Long, CompletableFuture<Reply>>()
    private val ids = AtomicLong(1)

    init {
      thread(isDaemon = true, name = "compare-$name") {
        process.inputStream.bufferedReader().forEachLine { line ->
          val json =
            runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
              ?: return@forEachLine
          val id = (json["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
          when {
            id != null ->
              pending
                .remove(id)
                ?.complete(
                  Reply(
                    (json["ok"] as? JsonPrimitive)?.booleanOrNull == true,
                    json["result"] as? JsonObject,
                    (json["error"] as? JsonPrimitive)?.contentOrNull,
                  ),
                )
            (json["event"] as? JsonPrimitive)?.contentOrNull == "ready" -> ready.complete(json)
          }
        }
        val exited = IllegalStateException("$name exited (${process.waitFor()}); see its log")
        ready.completeExceptionally(exited)
        pending.values.forEach { it.complete(Reply(false, null, exited.message)) }
      }
    }

    fun request(command: JsonObject, timeoutMs: Long): Reply {
      if (!process.isAlive) return Reply(false, null, "$name is not running")
      val id = ids.getAndIncrement()
      val future = CompletableFuture<Reply>()
      pending[id] = future
      synchronized(stdin) {
        stdin.write(JsonObject(command + ("id" to JsonPrimitive(id))).toString())
        stdin.newLine()
        stdin.flush()
      }
      return runCatching { future.get(timeoutMs, TimeUnit.MILLISECONDS) }
        .getOrElse { Reply(false, null, "no reply within ${timeoutMs / 1000}s") }
        .also { pending.remove(id) }
    }

    fun close() {
      runCatching { stdin.close() }
      if (!process.waitFor(CLOSE_WAIT_S, TimeUnit.SECONDS)) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
      }
    }
  }

  private class Reply(val ok: Boolean, val result: JsonObject?, val error: String?)

  private fun CompletableFuture<JsonObject>.awaitOr(what: String, cleanup: () -> Unit): JsonObject =
    runCatching {
      get(READY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }
    .getOrElse {
      cleanup()
      fail("$what did not start: ${it.cause?.message ?: it.message}")
    }

  companion object {
    private const val APKSIM = "apksim"
    private const val AGLOSE = "aglose"
    private const val DEFAULT_THRESHOLD = 0.02
    private const val READY_TIMEOUT_MS = 10 * 60_000L // The simulator's first launch converts dex.
    private const val STEP_TIMEOUT_MS = 60_000L
    private const val SETTLE_MS = 500L
    private const val LAUNCH_SETTLE_MS = 2_000L
    private const val CLOSE_WAIT_S = 10L
    /** A channel apart by more than this is a different pixel (antialiasing and fonts aside). */
    private const val CHANNEL_TOLERANCE = 48

    /** The simulator's display qualifiers for apksim's [ready]: the same dp size and density. */
    internal fun qualifiersFor(ready: JsonObject): String {
      val display = ready["display"] as? JsonObject
      fun int(key: String) = (display?.get(key) as? JsonPrimitive)?.intOrNull
      val dpi = int("densityDpi") ?: 420
      val widthDp = int("widthDp") ?: int("width")?.let { it * 160 / dpi } ?: 411
      val heightDp = int("heightDp") ?: int("height")?.let { it * 160 / dpi } ?: 914
      return "w${widthDp}dp-h${heightDp}dp-${dpi}dpi"
    }

    /** Every `text` (and `desc`) string anywhere in a hierarchy reply, whatever its shape. */
    internal fun textsOf(element: JsonElement): Set<String> = buildSet {
      fun walk(e: JsonElement) {
        when (e) {
          is JsonObject ->
            e.forEach { (key, value) ->
              if ((key == "text" || key == "desc") && value is JsonPrimitive && value.isString) {
                value.content.trim().takeIf(String::isNotEmpty)?.let(::add)
              } else walk(value)
            }
          is JsonArray -> e.forEach(::walk)
          else -> {}
        }
      }
      walk(element)
    }

    /**
     * The fraction of pixels that differ between [a] and [b], [b] scaled to [a]'s size (the two
     * displays round their pixel sizes differently), and an image of where, written to [diffFile].
     */
    internal fun pixelDiff(a: File, b: File, diffFile: File): Double {
      val first = ImageIO.read(a)
      val second = scaled(ImageIO.read(b), first.width, first.height)
      val diff = BufferedImage(first.width, first.height, BufferedImage.TYPE_INT_RGB)
      var differing = 0L
      for (y in 0 until first.height) {
        for (x in 0 until first.width) {
          val p = first.getRGB(x, y)
          val q = second.getRGB(x, y)
          val apart =
            maxOf(
              abs((p shr 16 and 0xff) - (q shr 16 and 0xff)),
              abs((p shr 8 and 0xff) - (q shr 8 and 0xff)),
              abs((p and 0xff) - (q and 0xff)),
            )
          if (apart > CHANNEL_TOLERANCE) {
            differing++
            diff.setRGB(x, y, Color.RED.rgb)
          } else {
            // The first image, faded: where the difference is reads against the screen.
            val grey = ((p shr 16 and 0xff) + (p shr 8 and 0xff) + (p and 0xff)) / 3
            val faded = 200 + grey * 55 / 255
            diff.setRGB(x, y, Color(faded, faded, faded).rgb)
          }
        }
      }
      ImageIO.write(diff, "png", diffFile)
      return differing.toDouble() / (first.width.toLong() * first.height)
    }

    private fun scaled(image: BufferedImage, width: Int, height: Int): BufferedImage {
      if (image.width == width && image.height == height) return image
      val out = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
      out.createGraphics().apply {
        setRenderingHint(
          RenderingHints.KEY_INTERPOLATION,
          RenderingHints.VALUE_INTERPOLATION_BILINEAR,
        )
        drawImage(image, 0, 0, width, height, null)
        dispose()
      }
      return out
    }

    private fun esc(text: String) =
      text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun fail(message: String): Nothing {
      System.err.println("android-simulator compare: $message")
      exitProcess(2)
    }

    private const val USAGE =
      """usage: android-simulator compare <app.apk> [--steps <steps.jsonl>] [--out <dir>]
                                 [--threshold F] [--java <home>] [--with apksim|aglose]

Run the APK on both backends, this simulator (Robolectric) and the Android CLI's experimental
`android apksim` (the real AOSP framework, API 37; macOS arm64 and Linux x86_64), with the same
display, and compare them: after the launch and after each step, both screens and their UI text.
A difference means one backend is wrong, most often a Robolectric shadow.

--steps <file>   control-channel commands, one JSON object a line ({"cmd":"tap","text":"Photos"}),
                 each sent to both; # comments. Use commands both backends answer (see
                 apksim-bridge --help)
--out <dir>      where report.json, index.html and the screenshots go (compare-<apk name>)
--threshold F    the fraction of pixels that may differ before a capture counts as differing
                 (default 0.02)
--with <backend> apksim (default): the Android CLI's. aglose, experimental: aglose's apksim, an
                 unrelated project, through aglose-bridge (see its --help); reported as `apksim` too
--java <home>    the simulator's JDK 21+, when the default is older

Exits 0 when every capture matches, 1 when any differs, 2 when a backend could not start."""
  }
}
