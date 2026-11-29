package ee.schimke.composeai.cli.simulator.browser

import java.net.URLDecoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * What a browser on Android does with a navigation it does not load itself: a URL of a scheme that
 * is not the web's (`myapp://cb?code=…`, `mailto:`, `tel:`) or an `intent:` URL becomes an intent
 * the browser starts, which is how an app's sign-in redirect comes back to it.
 */
internal object BrowserLinks {

  const val ACTION_VIEW = "android.intent.action.VIEW"
  const val CATEGORY_BROWSABLE = "android.intent.category.BROWSABLE"
  /** Core's `Intents` name for `FLAG_ACTIVITY_NEW_TASK`: a browser starts a link in a new task. */
  const val FLAG_NEW_TASK = "NEW_TASK"

  /** Schemes the browser loads, or that never leave it: no intent for these. */
  private val BROWSER_SCHEMES =
    setOf(
      "http",
      "https",
      "about",
      "data",
      "blob",
      "javascript",
      "file",
      "filesystem",
      "ws",
      "wss",
      "chrome",
      "chrome-error",
      "chrome-extension",
      "chrome-untrusted",
      "devtools",
      "view-source",
    )

  /** Whether [url] is one the browser loads itself (`http(s)`, `about:` and the like). */
  fun loadsItself(url: String): Boolean {
    val scheme = schemeOf(url) ?: return true
    return scheme in BROWSER_SCHEMES
  }

  /** The scheme of [url], lower case; null when it has none. */
  fun schemeOf(url: String): String? {
    val colon = url.indexOf(':')
    if (colon <= 0) return null
    val scheme = url.substring(0, colon)
    if (!scheme.first().isLetter() || scheme.any { !it.isLetterOrDigit() && it !in "+-." }) {
      return null
    }
    return scheme.lowercase()
  }

  /**
   * The `startActivity` intent spec (core's `Intents` JSON) a browser starts for [url], or null
   * when the browser loads [url] itself. A plain URL is a `VIEW` of it with `BROWSABLE`, as Chrome
   * starts one (a new task); an `intent:` URL is the intent it encodes ([fromIntentUrl]).
   */
  fun intentFor(url: String): JsonObject? {
    if (loadsItself(url)) return null
    if (schemeOf(url) == "intent") return fromIntentUrl(url)
    return buildJsonObject {
      put("action", ACTION_VIEW)
      put("data", url)
      putJsonArray("categories") { add(JsonPrimitive(CATEGORY_BROWSABLE)) }
      putJsonArray("flags") { add(JsonPrimitive(FLAG_NEW_TASK)) }
    }
  }

  /**
   * An `intent:` URL, as Chrome on Android reads it:
   * `intent://HOST/PATH#Intent;scheme=S;package=P;action=A;category=C;type=T;S.key=value;i.key=1;
   * B.key=true;end`. The data is `S://HOST/PATH` when a scheme is given (none without one); the
   * action defaults to `VIEW`; `BROWSABLE` and a new task are always added, and a `component` is
   * dropped, as Chrome does (a page may not name an app's unexported activity).
   * `S.browser_fallback_url`, the page to show when nothing handles the intent, is kept as an
   * extra. Null when the URL has no `#Intent;…;end` part.
   */
  fun fromIntentUrl(url: String): JsonObject? {
    val hash = url.indexOf("#Intent;")
    if (hash < 0) return null
    val body = url.substring(hash + "#Intent;".length)
    val end = body.lastIndexOf(";end")
    val fields =
      (if (end >= 0) body.substring(0, end) else body).split(';').filter { it.isNotEmpty() }
    val rest = url.substring("intent:".length, hash)
    var scheme: String? = null
    var action: String? = null
    var pkg: String? = null
    var type: String? = null
    val categories = mutableListOf(CATEGORY_BROWSABLE)
    val extras = linkedMapOf<String, kotlinx.serialization.json.JsonElement>()
    for (field in fields) {
      val eq = field.indexOf('=')
      if (eq <= 0) continue
      val key = field.substring(0, eq)
      val value = decode(field.substring(eq + 1))
      when (key) {
        "scheme" -> scheme = value
        "action" -> action = value
        "package" -> pkg = value
        "type" -> type = value
        "category" -> if (value !in categories) categories += value
        else ->
          when {
            key.startsWith("S.") -> extras[key.drop(2)] = JsonPrimitive(value)
            key.startsWith("B.") -> extras[key.drop(2)] = JsonPrimitive(value.toBoolean())
            key.startsWith("i.") ->
              value.toIntOrNull()?.let { extras[key.drop(2)] = typed("int", it) }
            key.startsWith("l.") ->
              value.toLongOrNull()?.let { extras[key.drop(2)] = typed("long", it) }
            key.startsWith("f.") ->
              value.toFloatOrNull()?.let { extras[key.drop(2)] = typed("float", it) }
            key.startsWith("d.") ->
              value.toDoubleOrNull()?.let { extras[key.drop(2)] = typed("double", it) }
          }
      }
    }
    return buildJsonObject {
      put("action", action ?: ACTION_VIEW)
      scheme?.let { put("data", "$it:$rest") }
      type?.let { put("type", it) }
      pkg?.let { put("package", it) }
      put("categories", JsonArray(categories.map(::JsonPrimitive)))
      putJsonArray("flags") { add(JsonPrimitive(FLAG_NEW_TASK)) }
      if (extras.isNotEmpty()) put("extras", JsonObject(extras))
    }
  }

  private fun typed(type: String, value: Number) = buildJsonObject {
    put("type", type)
    put("value", JsonPrimitive(value))
  }

  private fun decode(value: String): String = runCatching {
    URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8)
  }
    .getOrDefault(value)
}
