package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The control channel's `http` over apksim's network inspector: what the app sent and received, and
 * rules that answer in a server's place. apksim reads the app's connections themselves, so any HTTP
 * client's traffic is seen, and keeps the last 300 exchanges; they are fetched from it as they end,
 * while recording.
 *
 * apksim starts with the inspector ([OPTIONS]); credentials are redacted as it reads them.
 */
internal class AgloseHttp(
  private val event: (JsonObject) -> Unit,
  private val app: () -> AgloseApp,
) {
  private class Exchange(val id: Long, val row: JsonObject, var detail: JsonObject?) {
    /** Of the bodies still kept. */
    val weight
      get() = detail?.let { it.text("reqBody").length + it.text("respBody").length } ?: 0
  }

  private val lock = Any()
  private val kept = ArrayDeque<Exchange>()
  private var ids = 0L
  /** apksim's number of the last exchange read, in the present run of the app. */
  private var last = 0L
  @Volatile private var recording = false
  private var watcher: Thread? = null
  private var routes = listOf<JsonObject>()

  /** The app runs, for the first time or again: it has no rules and numbers exchanges from one. */
  fun started(record: Boolean) =
    synchronized(lock) {
      last = 0
      if (routes.isNotEmpty()) send(routes)
      if (record) recording = true
      if (recording) {
        pull()
        watch()
      }
    }

  fun handle(request: JsonObject): JsonObject {
    require(request.boolean("redact") != false) {
      "http: apksim redacts credentials as it reads them, so `redact` cannot be false"
    }
    request.boolean("record")?.let(::record)
    if (request.boolean("clear") == true) synchronized(lock) { kept.clear() }
    routes(request)
    pull()
    request.int("exchange")?.toLong()?.let { id ->
      val found = synchronized(lock) { kept.find { it.id == id } }
      return detail(
        found ?: throw IllegalArgumentException("no exchange $id (kept: the last $KEEP)"),
      )
    }
    val all = synchronized(lock) { kept.toList() }
    val har = request.string("har")?.let(::File)
    har?.writeText(har(all).toString())
    return buildJsonObject {
      put("recording", recording)
      put("hook", "apksim's network inspector")
      put("kept", all.size)
      put("routes", routes.size)
      har?.let { put("har", it.path) }
      put("exchanges", JsonArray(all.takeLast(request.int("limit") ?: LISTED).map(::summary)))
    }
  }

  /**
   * One request the app made, whatever became of it; or a connection (`CONNECT`, its [url] a host
   * and port) or lookup (`DNS`, a host) that failed or was not read, so that there is no request.
   */
  class Request(
    val at: Long,
    val method: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
  )

  /**
   * Told each request as it is read, which no later one can push out; quick, as it holds [lock].
   */
  @Volatile var onRequest: ((Request) -> Unit)? = null

  /** Reads what has ended by now. */
  fun catchUp() = pull()

  private fun request(row: JsonObject, detail: JsonObject) =
    Request(
      row.long("t") ?: 0,
      row.string("method").orEmpty(),
      detail.string("url") ?: row.string("url").orEmpty(),
      pairs(detail, "reqHeaders"),
      detail.bytes("reqBody"),
    )

  private fun record(on: Boolean) =
    synchronized(lock) {
      if (on && !recording) {
        last = rows(0).lastOrNull()?.long("id") ?: 0
        recording = true
        watch()
      } else if (!on && recording) {
        pull()
        recording = false
      }
    }

  private fun rows(after: Long): List<JsonObject> {
    val answer =
      try {
        app().command("network exchanges $after")
      } catch (e: Exception) {
        // What a build says that does not know the command.
        if ("unknown network profile" !in e.message.orEmpty()) throw e
        throw IllegalStateException("http: this apksim build does not list what the app sent", e)
      }
    return Json.parseToJsonElement(answer).jsonArray.map { it.jsonObject }
  }

  private fun watch() {
    if (watcher?.isAlive == true) return
    watcher =
      Thread(
          {
            while (recording) {
              // The app may be gone, or starting again: its exchanges are then the next run's.
              runCatching { pull() }
              Thread.sleep(PULL_MS)
            }
          },
          "aglose-http",
        )
        .apply {
          isDaemon = true
          start()
        }
  }

  /** What has ended since the last look, each told as an `http` event. */
  private fun pull() {
    synchronized(lock) {
      if (!recording) return
      for (row in rows(last)) {
        last = row.long("id") ?: continue
        val detail = runCatching {
          Json.parseToJsonElement(app().command("network detail $last")).jsonObject
        }
          .getOrNull()
        val exchange = Exchange(++ids, row, detail)
        onRequest?.invoke(request(row, detail ?: JsonObject(emptyMap())))
        kept += exchange
        while (kept.size > KEEP) kept.removeFirst()
        var weight = kept.sumOf { it.weight.toLong() }
        for (old in kept) {
          if (weight <= KEEP_CHARS || old === exchange) break
          weight -= old.weight
          old.detail = null
        }
        event(JsonObject(mapOf("event" to JsonPrimitive("http")) + summary(exchange)))
      }
    }
  }

  private fun summary(e: Exchange): JsonObject {
    val code = e.row.long("status") ?: 0
    val error = error(e)
    return buildJsonObject {
      put("id", e.id)
      put("state", if (error == null) "complete" else "failed")
      put("method", e.row["method"] ?: JsonNull)
      put("url", e.detail?.get("url") ?: e.row["url"] ?: JsonNull)
      put("code", code.takeIf { it != 0L })
      put("protocol", protocol(e.row))
      put("bytes", e.row.long("respBytes")?.takeIf { it >= 0 })
      put("ms", e.row.long("ms"))
      put("error", error)
    }
  }

  /** Why there was no answer; apksim has it in the body's place when a connection was not made. */
  private fun error(e: Exchange): String? =
    e.row.string("error")
      ?: if ((e.row.long("status") ?: 0) != 0L) null
      else
        e.detail?.bytes("respBody")?.toString(StandardCharsets.UTF_8)?.ifEmpty { null }
          ?: "no answer"

  private fun detail(e: Exchange): JsonObject {
    val detail =
      e.detail ?: throw IllegalArgumentException("exchange ${e.id}: its bodies are no longer kept")
    return JsonObject(
      summary(e) +
        buildJsonObject {
          put("requestHeaders", headers(detail, "reqHeaders"))
          put("responseHeaders", headers(detail, "respHeaders"))
          put("requestBody", body(detail, "req"))
          put("responseBody", body(detail, "resp"))
        },
    )
  }

  private fun body(detail: JsonObject, side: String): JsonObject = buildJsonObject {
    put("mimeType", header(detail, "${side}Headers", "Content-Type"))
    if (detail.boolean("${side}Cut") == true) put("note", CUT)
    val bytes = detail.bytes("${side}Body")
    if (bytes.isEmpty()) return@buildJsonObject
    put("size", bytes.size)
    val text = utf8(bytes)
    put("text", text ?: Base64.getEncoder().encodeToString(bytes))
    if (text == null) put("encoding", "base64")
  }

  // ---------------------------------------------------------------------------------------- HAR
  // 1.2

  private fun har(all: List<Exchange>) = buildJsonObject {
    putJsonObject("log") {
      put("version", "1.2")
      putJsonObject("creator") {
        put("name", "android-simulator")
        put("version", "1")
      }
      putJsonArray("pages") {}
      // A connection is not a request: a viewer, or a replay, has no use for one.
      put(
        "entries",
        JsonArray(
          all.filter { it.detail != null && it.row.string("method") !in NO_REQUEST }.map(::entry),
        ),
      )
    }
  }

  private fun entry(e: Exchange): JsonObject {
    val detail = checkNotNull(e.detail)
    val url = detail.text("url")
    val version = protocol(e.row).let { if (it.startsWith("http/")) it.uppercase() else it }
    val ms = e.row.long("ms") ?: 0
    val sent = detail.bytes("reqBody")
    val got = detail.bytes("respBody")
    return buildJsonObject {
      put("startedDateTime", Instant.ofEpochMilli(e.row.long("t") ?: 0).toString())
      put("time", ms)
      putJsonObject("request") {
        put("method", detail.text("method"))
        put("url", url)
        put("httpVersion", version)
        putJsonArray("cookies") {}
        put("headers", headers(detail, "reqHeaders"))
        put("queryString", query(url))
        put("headersSize", -1)
        put("bodySize", sent.size)
        if (sent.isNotEmpty()) {
          putJsonObject("postData") {
            put("mimeType", header(detail, "reqHeaders", "Content-Type").orEmpty())
            val text = utf8(sent)
            put("text", text ?: Base64.getEncoder().encodeToString(sent))
            if (text == null) put("comment", "base64")
          }
        }
      }
      putJsonObject("response") {
        put("status", e.row.long("status") ?: 0)
        put("statusText", "")
        put("httpVersion", version)
        putJsonArray("cookies") {}
        put("headers", headers(detail, "respHeaders"))
        putJsonObject("content") {
          put("size", got.size)
          put("mimeType", header(detail, "respHeaders", "Content-Type").orEmpty())
          if (got.isNotEmpty()) {
            val text = utf8(got)
            put("text", text ?: Base64.getEncoder().encodeToString(got))
            if (text == null) put("encoding", "base64")
          }
          if (detail.boolean("respCut") == true) {
            put("comment", CUT)
            // A replay fails such a request, rather than give the app a part.
            put("_apksimTruncated", true)
          }
        }
        put("redirectURL", header(detail, "respHeaders", "Location").orEmpty())
        put("headersSize", -1)
        put("bodySize", e.row.long("respBytes") ?: -1)
        error(e)?.let { put("_error", it) }
      }
      putJsonObject("cache") {}
      putJsonObject("timings") {
        put("send", 0)
        put("wait", ms)
        put("receive", 0)
      }
    }
  }

  private fun query(url: String): JsonArray = buildJsonArray {
    val raw = runCatching { URI(url).rawQuery }.getOrNull().orEmpty()
    for (pair in raw.split('&').filter { it.isNotEmpty() }) {
      addJsonObject {
        put("name", decoded(pair.substringBefore('=')))
        put("value", decoded(pair.substringAfter('=', "")))
      }
    }
  }

  private fun decoded(part: String) = runCatching {
    URLDecoder.decode(part, StandardCharsets.UTF_8)
  }
    .getOrDefault(part)

  // ---------------------------------------------------------------------------------------- routes

  private fun routes(request: JsonObject) =
    synchronized(lock) {
      var next = if (request.boolean("clearRoutes") == true) emptyList() else routes
      request["routes"]?.let { given ->
        next =
          when (given) {
            is JsonNull -> emptyList()
            is JsonArray -> given.map { it.jsonObject }
            else -> throw IllegalArgumentException("http: `routes` is a list of rules, or null")
          }
      }
      request["addRoute"]?.let { next = next + it.jsonObject }
      if (next != routes) {
        send(next)
        routes = next
      }
    }

  /** All of them at once: when one cannot be had, apksim keeps the rules that it has. */
  private fun send(all: List<JsonObject>) {
    val rules = all.flatMapIndexed { index, route ->
      try {
        rules(route)
      } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("http: route ${index + 1}: ${e.message}")
      }
    }
    require(rules.size <= MOST_RULES) { "http: the routes are over apksim's $MOST_RULES rules" }
    app().command((listOf("network rule set ${rules.size}") + rules).joinToString(" "))
  }

  /** `METHOD PATTERN STATUS LATENCY_MS TYPE BODY64 HEADERS64`, for each pattern of the route's. */
  private fun rules(route: JsonObject): List<String> {
    only(route, setOf("match", "respond", "fail", "delayMs"), "a route")
    val match = route["match"]?.jsonObject ?: JsonObject(emptyMap())
    only(match, setOf("method", "url", "host", "path"), "`match`")
    val method = match.string("method")?.ifBlank { null } ?: "*"
    val fail = route["fail"]?.takeIf { it !is JsonNull }
    require((fail == null) != (route["respond"] == null)) { "a route can `respond` or `fail`" }
    if (fail != null) {
      val how = failure(fail, route.int("delayMs") ?: 0)
      return patterns(match).map { "$method $it $how" }
    }
    val answer = route.getValue("respond").jsonObject
    only(
      answer,
      setOf("status", "delayMs", "headers", "contentType", "body", "bodyBase64", "bodyFile"),
      "`respond`",
    )
    val headers = answer["headers"]?.let(::given).orEmpty()
    val file = answer.string("bodyFile")?.let(::File)
    if (file != null) require(file.isFile) { "no such bodyFile: $file" }
    val body = answer["body"]?.takeIf { it !is JsonNull }
    val text = (body as? JsonPrimitive)?.content ?: body?.toString()
    val bytes =
      file?.readBytes()
        ?: answer.string("bodyBase64")?.let { Base64.getDecoder().decode(it) }
        ?: text.orEmpty().toByteArray()
    val type =
      answer.string("contentType")
        ?: headers.find { it.first.equals("Content-Type", ignoreCase = true) }?.second
        ?: when {
          file?.extension == "json" || text?.trimStart()?.firstOrNull() in listOf('{', '[') ->
            "application/json;charset=utf-8"
          text != null -> "text/plain;charset=utf-8"
          else -> "application/octet-stream"
        }
    val lines =
      headers
        .filterNot { it.first.equals("Content-Type", ignoreCase = true) }
        .joinToString("") { "${it.first}: ${it.second}\n" }
    val words =
      listOf(
        answer.int("status") ?: 200,
        answer.int("delayMs") ?: route.int("delayMs") ?: 0,
        type.replace(" ", ""),
        base64(bytes),
        base64(lines.toByteArray()),
      )
    return patterns(match).map { "$method $it ${words.joinToString(" ")}" }
  }

  private fun failure(fail: JsonElement, delayMs: Int): String {
    val given = fail as? JsonObject
    given?.let { only(it, setOf("kind", "delayMs"), "`fail`") }
    val kind = if (given != null) given.string("kind") else fail.jsonPrimitive.content
    val how =
      requireNotNull(FAILURES[kind]) {
        "apksim fails a request by ${FAILURES.keys.joinToString()}, not $kind"
      }
    return "fail ${given?.int("delayMs") ?: delayMs} $how - -"
  }

  private fun only(of: JsonObject, known: Set<String>, what: String) {
    val other = of.keys - known
    require(other.isEmpty()) { "apksim has no ${other.sorted().joinToString()} in $what" }
  }

  /** Headers as a map, or a list of `{name, value}`. */
  private fun given(headers: JsonElement): List<Pair<String, String>> =
    if (headers is JsonArray) {
      headers.map { it.jsonObject.text("name") to it.jsonObject.text("value") }
    } else headers.jsonObject.map { it.key to it.value.jsonPrimitive.content }

  /**
   * apksim matches a whole URL, with `*` for anything; without a `*` its pattern is found anywhere
   * in one.
   */
  private fun patterns(match: JsonObject): List<String> {
    val url = match.string("url")?.ifBlank { null }
    val host = match.string("host")?.ifBlank { null }
    val path = match.string("path")?.ifBlank { null }
    if (url != null) {
      require(host == null && path == null) { "apksim takes `url`, or `host` and `path`" }
      return listOf(whole(url))
    }
    if (host == null && path == null) return listOf("*")
    val paths =
      when {
        path == null || path == "/*" -> listOf("/*")
        path.endsWith('*') -> listOf(path)
        else -> listOf(path, "$path?*") // a path is matched without its query
      }
    return listOf("http", "https").flatMap { scheme ->
      paths.map { whole("$scheme://${host ?: "*"}$it") }
    }
  }

  /**
   * [pattern] with a `*`, at its start if it had none: a URL that ends so, not all it is part of.
   */
  private fun whole(pattern: String): String {
    require(pattern.none { it.isWhitespace() }) { "a pattern has no spaces: $pattern" }
    if ('*' in pattern) return pattern
    require("://" in pattern && pattern.substringAfter("://").trimEnd('/').contains('/')) {
      "apksim needs a path or a `*` in the URL $pattern"
    }
    return "*$pattern"
  }

  private fun base64(bytes: ByteArray) =
    if (bytes.isEmpty()) "-" else Base64.getEncoder().encodeToString(bytes)

  companion object {
    /** Of a request on its way; a failed lookup or TLS handshake comes before there is one. */
    private val FAILURES =
      mapOf("connectionReset" to "reset", "eof" to "eof", "timeout" to "timeout")
    private const val KEEP = 1000
    /** Of bodies, in base64: the oldest exchanges are kept without theirs beyond it. */
    private const val KEEP_CHARS = 64L shl 20
    private const val LISTED = 50
    private const val PULL_MS = 250L
    private const val MOST_RULES = 256
    private const val CUT = "truncated at 262144 bytes"
    private val NO_REQUEST = setOf("CONNECT", "DNS")

    val FIELDS =
      mapOf(
        "http" to
          setOf("record", "clear", "exchange", "har", "redact", "limit") +
            setOf("routes", "addRoute", "clearRoutes"),
      )

    /** What apksim is started with. The inspector only reads until there is a route. */
    val OPTIONS = listOf("--network-inspect", "--network-inspect-rules", "$MOST_RULES")

    /** `http/1.1`, `h2`: OkHttp's names. */
    private fun protocol(row: JsonObject): String =
      when (val http = row.string("http")) {
        null -> "http/1.1"
        "HTTP/2",
        "HTTP/2.0" -> "h2"
        else -> http.lowercase()
      }

    private fun headers(detail: JsonObject, key: String): JsonArray = buildJsonArray {
      for ((name, value) in pairs(detail, key)) {
        addJsonObject {
          put("name", name)
          put("value", value)
        }
      }
    }

    private fun header(detail: JsonObject, key: String, name: String): String? =
      pairs(detail, key).find { it.first.equals(name, ignoreCase = true) }?.second

    private fun pairs(detail: JsonObject, key: String): List<Pair<String, String>> =
      detail[key]?.jsonArray.orEmpty().map { header ->
        header.jsonArray.let { it[0].jsonPrimitive.content to it[1].jsonPrimitive.content }
      }

    private fun utf8(bytes: ByteArray): String? =
      try {
        StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
      } catch (e: CharacterCodingException) {
        null
      }

    private fun JsonObject.text(key: String) = string(key).orEmpty()

    private fun JsonObject.long(key: String) = this[key]?.jsonPrimitive?.longOrNull

    private fun JsonObject.bytes(key: String): ByteArray = Base64.getDecoder().decode(text(key))
  }
}
