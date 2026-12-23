package ee.schimke.composeai.simulator.service

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.TreeMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * One language model every session's apps share as their on-device model (`SIM_GENAI_URL`): an
 * OpenAI-compatible server, such as `simulator/nano`. This service asks it, not the app or its
 * simulator, so a runner with no network needs none for it: a prompt comes as the simulator's
 * `genai` event and is answered with `genai respond`, over the link the session already has.
 *
 * The prompt is an app's, so it is not passed through: [body] rebuilds it from the text and the
 * function calls it holds, within limits, and drops the rest (a picture's address would have the
 * server fetch it).
 */
class SimulatorSharedModel(
  baseUrl: String,
  private val timeout: Duration = Duration.ofMinutes(4),
) {
  private val url = URI.create(baseUrl.trimEnd('/') + "/chat/completions")
  private val http: HttpClient =
    HttpClient.newBuilder()
      .version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(Duration.ofSeconds(10))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build()

  /**
   * Answers [request], a `genai` event's, passing its text to [onText] as it is written, and
   * returns what is left for `respond`: `functionCalls`, and `finishReason` when it was cut short.
   * The request, and with it the model's work, ends when [timeout] is up, when [waiting] says the
   * app no longer wants the answer, and on an exception from [onText].
   */
  fun answer(
    request: JsonObject,
    waiting: () -> Boolean = { true },
    onText: (String) -> Unit,
  ): JsonObject {
    val sent =
      http.sendAsync(
        HttpRequest.newBuilder(url)
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body(request).toString()))
          .build(),
        HttpResponse.BodyHandlers.ofInputStream(),
      )
    // HttpRequest.timeout covers the wait for the headers only, so a server that stalls after them
    // would hold this thread for good.
    val deadline = System.nanoTime() + timeout.toNanos()
    val stopped = AtomicReference<String?>(null)
    val watch =
      watcher.scheduleWithFixedDelay(
        {
          val why =
            when {
              System.nanoTime() - deadline >= 0 -> "the model took over ${timeout.toSeconds()}s"
              !waiting() -> "the app stopped waiting"
              else -> null
            }
          if (why != null) {
            stopped.compareAndSet(null, why)
            if (!sent.cancel(true)) sent.thenAccept { it.body().close() }
          }
        },
        WATCH_MILLIS,
        WATCH_MILLIS,
        TimeUnit.MILLISECONDS,
      )
    try {
      val response = sent.get()
      val answer =
        response.body().use { stream ->
          if (response.statusCode() != 200) {
            val why = stream.readNBytes(500).decodeToString()
            throw IOException("the model answered ${response.statusCode()}: $why")
          }
          read(stream.bufferedReader().lineSequence(), onText)
        }
      // A stream closed under its reader can look like one that ended.
      stopped.get()?.let { throw IOException(it) }
      return answer
    } catch (e: Exception) {
      throw stopped.get()?.let { IOException(it, e) } ?: (e as? ExecutionException)?.cause ?: e
    } finally {
      watch.cancel(false)
    }
  }

  companion object {
    /** A prompt's messages and functions together, as JSON; Gemini Nano takes about 16 KB. */
    const val MAX_REQUEST_CHARS = 64 * 1024

    /** The longest answer asked for, whatever the app wants. */
    const val MAX_ANSWER_TOKENS = 512

    /** How often a running request is checked for its deadline and for an app that gave up. */
    private const val WATCH_MILLIS = 250L

    private val watcher = Executors.newSingleThreadScheduledExecutor { task ->
      Thread(task, "simulator-shared-model").apply { isDaemon = true }
    }

    private val ROLES = setOf("system", "user", "assistant", "tool")

    /** What the model is sent for [request]. Throws [IllegalArgumentException] when too large. */
    internal fun body(request: JsonObject): JsonObject {
      val out = buildJsonObject {
        put(
          "messages",
          buildJsonArray { (request["messages"] as? JsonArray)?.forEach { add(message(it)) } },
        )
        (request["tools"] as? JsonArray)
          ?.takeIf { it.isNotEmpty() }
          ?.let { tools ->
            put(
              "tools",
              buildJsonArray {
                for (tool in tools) {
                  val function = (tool as? JsonObject)?.get("function") as? JsonObject ?: continue
                  add(
                    buildJsonObject {
                      put("type", "function")
                      put(
                        "function",
                        JsonObject(function.filterKeys { it in FUNCTION_KEYS }),
                      )
                    },
                  )
                }
              },
            )
          }
        number(request, "temperature")?.let { put("temperature", it.coerceIn(0.0, 2.0)) }
        put(
          "max_tokens",
          ((request["max_tokens"] as? JsonPrimitive)?.longOrNull ?: Long.MAX_VALUE).coerceIn(
            1L,
            MAX_ANSWER_TOKENS.toLong(),
          ),
        )
        put("stream", true)
      }
      require(out.toString().length <= MAX_REQUEST_CHARS) { "the prompt is too large" }
      return out
    }

    private val FUNCTION_KEYS = setOf("name", "description", "parameters")

    private fun number(from: JsonObject, key: String): Double? =
      (from[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }

    private fun message(element: JsonElement): JsonObject {
      val message = element as? JsonObject ?: throw IllegalArgumentException("a message is JSON")
      val role = string(message, "role")
      require(role in ROLES) { "a message's role is one of $ROLES" }
      return buildJsonObject {
        put("role", role)
        put("content", text(message["content"]))
        string(message, "tool_call_id")?.let { put("tool_call_id", it) }
        (message["tool_calls"] as? JsonArray)?.let { calls ->
          put(
            "tool_calls",
            buildJsonArray {
              for (call in calls) {
                val function = (call as? JsonObject)?.get("function") as? JsonObject ?: continue
                add(
                  buildJsonObject {
                    put("id", string(call, "id").orEmpty())
                    put("type", "function")
                    put(
                      "function",
                      buildJsonObject {
                        put("name", string(function, "name").orEmpty())
                        put("arguments", string(function, "arguments").orEmpty().ifEmpty { "{}" })
                      },
                    )
                  },
                )
              }
            },
          )
        }
      }
    }

    /** A message's text: its content, or its text parts; a picture is left out. */
    private fun text(content: JsonElement?): String =
      when (content) {
        is JsonArray ->
          content
            .mapNotNull { (it as? JsonObject)?.let { p -> string(p, "text") } }
            .joinToString("")
        is JsonPrimitive -> content.contentOrNull.orEmpty()
        else -> ""
      }

    private fun string(from: JsonObject, key: String): String? =
      (from[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    /** Reads a streamed completion's server-sent events. */
    internal fun read(lines: Sequence<String>, onText: (String) -> Unit): JsonObject {
      class Call(var id: String = "", var name: String = "", var arguments: String = "")
      val calls = TreeMap<Int, Call>()
      var finish: String? = null
      for (line in lines) {
        if (!line.startsWith("data:")) continue
        val data = line.removePrefix("data:").trim()
        if (data == "[DONE]") break
        val event = Json.parseToJsonElement(data) as? JsonObject ?: continue
        event["error"]?.let { throw IOException("the model failed: $it") }
        val choice = (event["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
        string(choice, "finish_reason")?.let { finish = it }
        val delta = choice["delta"] as? JsonObject ?: continue
        string(delta, "content")?.takeIf { it.isNotEmpty() }?.let(onText)
        (delta["tool_calls"] as? JsonArray)?.forEachIndexed { i, part ->
          if (part !is JsonObject) return@forEachIndexed
          val index = (part["index"] as? JsonPrimitive)?.intOrNull ?: i
          val call = calls.getOrPut(index) { Call() }
          string(part, "id")?.let { call.id = it }
          val function = part["function"] as? JsonObject ?: return@forEachIndexed
          call.name += string(function, "name").orEmpty()
          call.arguments += string(function, "arguments").orEmpty()
        }
      }
      return buildJsonObject {
        if (calls.isNotEmpty()) {
          put(
            "functionCalls",
            buildJsonArray {
              for (call in calls.values) {
                add(
                  buildJsonObject {
                    put("id", call.id)
                    put("name", call.name)
                    put("arguments", call.arguments)
                  },
                )
              }
            },
          )
        }
        if (finish == "length") put("finishReason", "length")
      }
    }
  }
}
