package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.util.Base64
import java.util.zip.ZipFile
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * What the app keeps (`db`, `prefs`, `datastore`) and what content providers do (`content`), over
 * our `app-data` plugin's commands of the same names, which answer JSON. [entries] lists the names
 * in one of the app's folders.
 */
internal class AgloseData(
  private val entries: (String) -> List<String>,
  private val app: () -> AgloseApp,
) {
  fun handle(cmd: String, request: JsonObject): JsonObject =
    when (cmd) {
      "db" -> db(request)
      "prefs" -> prefs(request)
      "content",
      "query" -> content(cmd, request)
      else -> datastore(request)
    }

  private fun ask(command: String): JsonObject = Json.parseToJsonElement(tell(command)).jsonObject

  /**
   * What takes longer than the app's main thread may wait answers `{"later":ID}` until it is done.
   */
  private fun tell(command: String): String {
    val app = app()
    var answer = app.command("$PLUGIN $command")
    val until = System.nanoTime() + PATIENCE.inWholeNanoseconds
    while (true) {
      val id = LATER.matchEntire(answer)?.groupValues?.get(1) ?: return answer
      if (System.nanoTime() > until) {
        throw AgloseCommandFailed(
          "${command.substringBefore(' ')}: no answer after $PATIENCE; the app may hold a transaction",
        )
      }
      Thread.sleep(POLL_MS)
      answer = app.command("$PLUGIN later $id")
    }
  }

  private fun db(request: JsonObject): JsonObject {
    val name = request.string("name")
    val sql = request.string("sql")
    if (sql == null) {
      if (name != null) {
        return buildJsonObject { put("database", described(ask("db ${word(name)}"))) }
      }
      return buildJsonObject { put("databases", JsonArray(databases().map(::described))) }
    }
    // As the simulator: an app with one database needs no name.
    val of =
      name
        ?: databases()
          .map { it.getValue("name").jsonPrimitive.content }
          .let {
            require(it.size == 1) { "db: `name` is required (${it.joinToString()})" }
            it.single()
          }
    val command = buildString {
      append("db ${word(of)}")
      if (request.boolean("write") == true) append(" write")
      request.int("limit")?.let { append(" limit=$it") }
      request["args"]?.let { append(" args=${base64(it.toString())}") }
      append(" sql=${base64(sql)}")
    }
    val answer =
      try {
        ask(command)
      } catch (e: AgloseCommandFailed) {
        if ("may change the database" !in e.message.orEmpty()) throw e
        throw IllegalArgumentException("db: this may change the database; `write` allows it", e)
      }
    val rows = answer["rows"]?.jsonArray ?: return answer
    return JsonObject(answer + ("count" to JsonPrimitive(rows.size)))
  }

  private fun databases() = ask("db").getValue("databases").jsonArray.map { it.jsonObject }

  /** Marks the tables that are not the app's own, as the simulator does. */
  private fun described(database: JsonObject): JsonObject {
    val tables = database["tables"]?.jsonArray ?: return database
    val marked = tables.map { table ->
      val name = table.jsonObject.getValue("name").jsonPrimitive.content
      val internal = name.startsWith("sqlite_") || name in INTERNAL
      JsonObject(table.jsonObject + ("internal" to JsonPrimitive(internal)))
    }
    return JsonObject(database + ("tables" to JsonArray(marked)))
  }

  private fun prefs(request: JsonObject): JsonObject {
    val op = request.string("op") ?: "list"
    require(op in OPS) { "prefs: `op` is ${OPS.joinToString()}, not $op" }
    if (op == "list") {
      val stores = entries(DATASTORE).filterNot { it.endsWith(".tmp") }
      return buildJsonObject {
        put("sharedPreferences", names(ask("prefs").keys))
        put(
          "dataStores",
          names(stores.filter { it.endsWith(PREFERENCES) }.map { it.removeSuffix(PREFERENCES) }),
        )
        put("protoDataStores", names(stores.filterNot { it.endsWith(PREFERENCES) }))
      }
    }
    val name = request.string("name")
    when (val store = store(request.string("store"), name)) {
      SHARED -> {}
      PREFERENCES -> {
        require(op == "get") {
          "prefs: apksim only reads a DataStore: the app keeps its own copy in memory"
        }
        return entriesOf(
          requireNotNull(name) { "prefs: `name` is required" }.removeSuffix(PREFERENCES),
        )
      }
      else -> throw IllegalArgumentException("prefs: the aglose backend reads no $store store")
    }
    if (op == "get" && name == null) {
      return buildJsonObject {
        put("sharedPreferences", JsonObject(ask("prefs").mapValues { typed(it.value.jsonObject) }))
      }
    }
    requireNotNull(name) { "prefs: `name` is required" }
    val key = request.string("key")
    val value = request["value"].takeIf { it != JsonNull }
    return when {
      op == "get" -> read(name, key)
      op == "clear" -> {
        // One that is not there is as good as cleared.
        if (name in ask("prefs")) tell("prefs clear ${word(name)}")
        buildJsonObject {
          put("name", name)
          put("cleared", true)
        }
      }
      key == null -> throw IllegalArgumentException("prefs: `key` is required")
      op == "remove" || value == null -> {
        if (name in ask("prefs")) tell("prefs remove ${word(name)} ${word(key)}")
        buildJsonObject {
          put("name", name)
          put("removed", key)
        }
      }
      else -> {
        val (type, text) = put(value, request.string("type"))
        tell("prefs set ${word(name)} ${word(key)} $type ${word(text)}".trimEnd())
        read(name, key)
      }
    }
  }

  private fun read(name: String, key: String?): JsonObject {
    val all = ask("prefs")[name]?.let { typed(it.jsonObject) } ?: JsonObject(emptyMap())
    return buildJsonObject {
      put("name", name)
      if (key == null) {
        put("entries", all)
      } else {
        put("key", key)
        put("exists", key in all)
        all[key]?.jsonObject?.forEach { (field, value) -> put(field, value) }
      }
    }
  }

  /**
   * `sharedprefs`, `datastore` or what neither is: as asked, else by the name and the files there.
   */
  private fun store(asked: String?, name: String?): String =
    when (asked?.lowercase()) {
      "sharedprefs",
      "sharedpreferences" -> SHARED
      "datastore",
      "preferencesdatastore" -> PREFERENCES
      null -> {
        val files = if (name == null) emptyList() else entries(DATASTORE)
        when {
          name == null -> SHARED
          name.endsWith(PREFERENCES) || "$name$PREFERENCES" in files -> PREFERENCES
          name.endsWith(".pb") || name in files || "$name.pb" in files -> "proto"
          else -> SHARED
        }
      }
      else -> asked
    }

  /** apksim's type for a value, and the value as its command takes it. */
  private fun put(value: JsonElement, type: String?): Pair<String, String> {
    val inferred = type.isNullOrEmpty() && value is JsonArray
    if (inferred || type.equals("stringset", ignoreCase = true)) {
      val items = (value as? JsonArray) ?: listOf(value)
      return "set" to buildJsonArray { items.forEach { add(JsonPrimitive(plain(it))) } }.toString()
    }
    val text = plain(value)
    val primitive = value as? JsonPrimitive
    val named =
      when (type?.lowercase()) {
        null,
        "" ->
          when {
            primitive == null || primitive.isString -> "string"
            primitive.booleanOrNull != null -> "boolean"
            primitive.longOrNull != null ->
              if (primitive.content.toIntOrNull() != null) "int" else "long"
            else -> "float"
          }
        "bool" -> "boolean"
        "boolean",
        "int",
        "long",
        "float",
        "string" -> type.lowercase()
        else ->
          throw IllegalArgumentException(
            "prefs: `type` is boolean, int, long, float, string or stringSet, not $type",
          )
      }
    return named to text
  }

  private fun plain(value: JsonElement) = (value as? JsonPrimitive)?.content ?: value.toString()

  private fun datastore(request: JsonObject): JsonObject {
    request.string("name")?.let {
      return entriesOf(it.removeSuffix(PREFERENCES))
    }
    val stores = ask("datastore").mapValues { (_, store) -> typed(store.jsonObject) }
    return buildJsonObject { put("dataStores", JsonObject(stores)) }
  }

  private fun entriesOf(name: String) = buildJsonObject {
    put("name", name)
    put("store", "datastore")
    put("entries", typed(ask("datastore ${word(name)}")))
  }

  /** The simulator's name for a set. A store that cannot be read is an `error` instead of keys. */
  private fun typed(entries: JsonObject) =
    JsonObject(
      entries.mapValues { (_, entry) ->
        if (entry is JsonObject && entry["type"] == JsonPrimitive("set")) {
          JsonObject(entry + ("type" to JsonPrimitive("stringSet")))
        } else {
          entry
        }
      },
    )

  /** `query` is `content`'s own first `op`, under a name of its own. */
  private fun content(cmd: String, request: JsonObject): JsonObject {
    val op = request.string("op") ?: "query"
    val fields =
      CONTENT_OPS[op]
        ?: throw IllegalArgumentException(
          "$cmd: `op` is ${CONTENT_OPS.keys.joinToString()}, not $op",
        )
    val extra = request.keys.intersect(CONTENT) - fields - setOf("op", "uri")
    require(extra.isEmpty()) { "$cmd: $op takes no ${extra.joinToString()}" }
    val uri = requireNotNull(request.string("uri")) { "$cmd: `uri` is required" }
    fun strings(field: String) = (request[field] as? JsonArray)?.map(::plain)
    val answer =
      ask(
        buildString {
          append("content $op ${uri.replace(Regex("\\s"), "%20")}")
          strings("projection")?.let { append(" columns=${word(it.joinToString(":"))}") }
          request.string("selection")?.let { append(" where=${word(it)}") }
          strings("args")?.let {
            append(" args=${base64(JsonArray(it.map(::JsonPrimitive)).toString())}")
          }
          request.string("sort")?.let { append(" sort=${word(it)}") }
          if (op == "query") append(" limit=${request.int("limit") ?: ROWS}")
          if ("values" in fields) append(" values=${base64(values(cmd, request).toString())}")
        },
      )
    val rows = answer["rows"]?.jsonArray ?: return answer
    // As the simulator has them: text, whatever the column's type.
    val cells = rows.map { row -> JsonArray(row.jsonArray.map(::cell)) }
    return JsonObject(answer + ("rows" to JsonArray(cells)))
  }

  private fun cell(value: JsonElement): JsonElement =
    when (value) {
      is JsonNull -> value
      is JsonObject -> JsonPrimitive("<blob>")
      else -> JsonPrimitive(plain(value))
    }

  /** Plain values, or `{"type":...,"value":...}` as a shell's `--bind` has them. */
  private fun values(cmd: String, request: JsonObject): JsonObject {
    val given =
      requireNotNull(request["values"] as? JsonObject) { "$cmd: `values`, an object, is required" }
    return JsonObject(
      given.mapValues { (name, value) ->
        val type = (value as? JsonObject)?.string("type") ?: return@mapValues value
        val text = value["value"]?.let(::plain).orEmpty()
        val typed =
          when (type) {
            "string" -> JsonPrimitive(text)
            "boolean" -> text.toBooleanStrictOrNull()?.let(::JsonPrimitive)
            "int",
            "long" -> text.toLongOrNull()?.let(::JsonPrimitive)
            "float",
            "double" -> text.toDoubleOrNull()?.let(::JsonPrimitive)
            "null" -> JsonNull
            else -> throw IllegalArgumentException("$cmd: unknown value type $type for $name")
          }
        requireNotNull(typed) { "$cmd: $name is no $type: $text" }
      },
    )
  }

  private fun names(of: Collection<String>) = JsonArray(of.sorted().map(::JsonPrimitive))

  private fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

  /** One word of a command: what would end it, and the sign that says so, as `%XX`. */
  private fun word(text: String) =
    text.replace(Regex("[%\\s\\p{Cntrl}]")) { found ->
      found.value.toByteArray().joinToString("") { "%%%02X".format(it) }
    }

  companion object {
    private const val PLUGIN = "plugin app-data"
    private val LATER = Regex("""\{"later":(\d+)}""")
    private val PATIENCE = 30.seconds
    private const val POLL_MS = 30L
    private const val DATASTORE = "files/datastore"
    private const val PREFERENCES = ".preferences_pb"
    private const val SHARED = "sharedprefs"
    private val INTERNAL = setOf("android_metadata", "room_master_table")

    /** The simulator's own limit. */
    private const val ROWS = 50
    private val CONTENT_OPS =
      mapOf(
        "query" to setOf("projection", "selection", "args", "sort", "limit"),
        "insert" to setOf("values"),
        "update" to setOf("values", "selection", "args"),
        "delete" to setOf("selection", "args"),
      )
    private val CONTENT = CONTENT_OPS.values.flatten().toSet() + setOf("op", "uri")
    private val OPS = listOf("list", "get", "set", "remove", "clear")

    /** Whether an apksim build can run the plugin: it needs only a plugin's one control command. */
    fun available(launcher: File): Boolean = runCatching {
      ZipFile(File(launcher.canonicalFile.parentFile, "work/apksim.jar")).use { jar ->
        val context = jar.getEntry("dev/apksim/plugin/PluginContext.class")
        "(Ldev/apksim/plugin/CommandHandler;)V" in
          jar.getInputStream(context).readBytes().decodeToString()
      }
    }
      .getOrDefault(false)

    val FIELDS =
      mapOf(
        "db" to setOf("name", "sql", "args", "limit", "write"),
        "prefs" to setOf("op", "name", "store", "key", "value", "type"),
        "datastore" to setOf("name"),
        "content" to CONTENT,
        "query" to CONTENT,
      )
  }
}
