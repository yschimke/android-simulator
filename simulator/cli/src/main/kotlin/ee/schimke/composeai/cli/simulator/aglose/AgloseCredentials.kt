package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.aglose.AgloseGoogle.Companion.play
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The `credentials` command: Credential Manager's requests and the saved passwords, which our Play
 * services plugin answers and keeps. Its one sheet offers accounts, passwords and passkeys alike.
 */
internal class AgloseCredentials(private val app: () -> AgloseApp) {

  fun handle(request: JsonObject): JsonObject {
    request.string("policy")?.let {
      val choice = POLICIES[it]
      require(choice != null) {
        "credentials: `policy` is ${POLICIES.keys.joinToString()}, not $it"
      }
      act("google choose $choice")
    }
    (request["save"] as? JsonObject)?.let { save ->
      act("google passwords save ${word(save.required("id"))} ${word(save.required("password"))}")
    }
    if (request.boolean("forget") == true) act("google passwords clear")
    val answered = request["answer"]
    if (answered != null) {
      // The sheet closes before the reply says what is still waiting.
      act("google answer ${word(answer(answered as? JsonObject, request.string("answer")))}")
    }
    val policy = CHOICE.find(act("google"))?.groupValues?.get(1)
    val waiting = act("google waiting")
    return buildJsonObject {
      if (answered != null) put("answered", true)
      put("policy", POLICIES.entries.firstOrNull { it.value == policy }?.key ?: policy)
      put("passwords", Json.parseToJsonElement(act("google passwords")))
      put(
        "waiting",
        JsonArray(if (waiting == "none") emptyList() else listOf(Json.parseToJsonElement(waiting))),
      )
    }
  }

  /** A word for the sheet's first entry, cancelling it, or an entry's own name. */
  private fun answer(entry: JsonObject?, name: String?): String =
    when {
      entry != null -> {
        val by = listOf("credentialId", "id").firstNotNullOfOrNull { entry.string(it) }
        require(by != null && "password" !in entry && "type" !in entry) {
          "credentials: on apksim an `answer` names an entry of the sheet, by `credentialId` or " +
            "`id`; `save` a password beforehand to have it offered"
        }
        by
      }
      name in ANSWERS -> ANSWERS.getValue(name!!)
      else ->
        throw IllegalArgumentException(
          "credentials: on apksim `answer` is ${ANSWERS.keys.joinToString()} or an entry, not $name",
        )
    }

  private fun word(text: String) = URLEncoder.encode(text, Charsets.UTF_8)

  private fun act(line: String): String = app().play(line)

  companion object {
    val FIELDS = setOf("policy", "answer", "save", "forget")

    private val POLICIES = mapOf("auto" to "first", "ask" to "ask", "cancel" to "cancel")
    private val ANSWERS =
      mapOf("continue" to "first", "save" to "first", "google" to "google", "cancel" to "cancel")
    private val CHOICE = Regex(""" choose=(\S+)""")
  }
}
