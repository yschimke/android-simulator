package ee.schimke.composeai.cli.simulator.device

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The emulator console on the device's even port (`telnet localhost 5554`, `adb emu …`): device
 * identity (`avd name`, `avd path`, `avd id`, `avd status`, `avd discoverypath`, `avd restart`),
 * foldable controls (`fold`, `unfold`, `posture`), resizable modes (`resize-display`), display
 * rotation and multi-display (`rotate`, `multidisplay`), location (`geo fix`), battery (`power`),
 * SMS (`sms send`), fingerprint (`finger touch`/`remove`), virtual sensors and physical model
 * (`sensor`, `physics`), network and cellular (`network`, `gsm`), input events (`event`),
 * screenshots (`screenrecord screenshot`), `restart`, and `kill`.
 *
 * Lines end `\r\n`, every answer with `OK` or `KO: …`, as the emulator's do. Connections must
 * authenticate with `auth <token>` matching `~/.emulator_console_auth_token` before running
 * commands other than `auth`, `help`, `ping`, `quit`, and `exit`. On startup,
 * `~/.emulator_console_auth_token` is created with owner-only permissions if missing.
 */
internal class EmulatorConsole(
  private val device: VirtualDevice,
  private val avdPath: String,
  private val discoveryPath: () -> String?,
  private val onPostureChanged: (String) -> Unit = {},
  private val onHingeAngleChanged: (String, Float) -> Unit = { posture, _ ->
    onPostureChanged(posture)
  },
  private val authHome: File = File(System.getProperty("user.home")),
) : AutoCloseable {

  private val server = ServerSocket(device.config.consolePort, 10, InetAddress.getLoopbackAddress())
  private val clients = java.util.concurrent.CopyOnWriteArrayList<Socket>()

  internal val authToken: String by lazy { loadOrCreateAuthToken(authHome) }

  val port: Int
    get() = server.localPort

  fun start(): EmulatorConsole {
    // Ensure the auth token exists and is loaded before accepting any connections.
    authToken
    Thread(
        {
          while (!server.isClosed) {
            val socket =
              try {
                server.accept()
              } catch (_: IOException) {
                break
              }
            clients += socket
            Thread({ session(socket) }, "console").apply {
              isDaemon = true
              start()
            }
          }
        },
        "console-accept",
      )
      .apply {
        isDaemon = true
        start()
      }
    return this
  }

  private fun session(socket: Socket) {
    try {
      socket.use {
        val out = socket.getOutputStream().bufferedWriter()
        fun send(text: String) {
          out.write(text.replace("\n", "\r\n"))
          out.write("\r\n")
          out.flush()
        }
        send("Android Console: type 'help' for a list of commands\nOK")
        var authenticated = false
        var consecutiveFailures = 0
        socket.getInputStream().bufferedReader().useLines { lines ->
          for (raw in lines) {
            if (isHttpRequestLine(raw)) return
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line == "quit" || line == "exit") return
            val words = line.split(Regex("\\s+"))
            val cmd = words[0]
            if (cmd == "auth") {
              val supplied = words.getOrNull(1)
              if (supplied != null && words.size == 2 && constantTimeEquals(supplied, authToken)) {
                authenticated = true
                consecutiveFailures = 0
                send("OK")
              } else {
                consecutiveFailures++
                send("KO: auth token does not match")
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) return
              }
              continue
            }
            if (!authenticated && cmd !in UNAUTHENTICATED_COMMANDS) {
              consecutiveFailures++
              send("KO: authentication required; run 'auth <auth_token>'")
              if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) return
              continue
            }
            val answer =
              try {
                answerLine(line)
              } catch (e: Exception) {
                "KO: ${e.message ?: e}"
              }
            if (answer.startsWith("KO:")) {
              consecutiveFailures++
            } else {
              consecutiveFailures = 0
            }
            send(answer)
            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) return
            if (line == "kill") {
              device.stop()
              return
            }
          }
        }
      }
    } catch (_: IOException) {
      // Client disconnected.
    } finally {
      clients -= socket
    }
  }

  /** One command's answer, ending `OK` or `KO: …`. Preserves spaces for SMS/event text payloads. */
  internal fun answerLine(line: String): String {
    val words = line.trim().split(Regex("\\s+"))
    if (words.isEmpty() || words[0].isEmpty()) return "OK"
    if (words[0] == "sms" && words.getOrNull(1) == "send") {
      return smsSend(line)
    }
    if (words[0] == "event" && words.getOrNull(1) == "text") {
      return eventText(line)
    }
    return answer(words)
  }

  /** One command's answer, ending `OK` or `KO: …`. */
  internal fun answer(words: List<String>): String =
    when (words[0]) {
      "auth" -> "KO: usage: auth <auth_token>"
      "ping" -> "I am alive!\nOK"
      "help",
      "help-verbose" ->
        "Android console commands:\n\n" +
          "    avd, event, finger, fold, geo, gsm, kill, multidisplay, network,\n" +
          "    physics, ping, posture, power, quit, resize-display, restart, rotate,\n" +
          "    screenrecord, sensor, sms, unfold\nOK"
      "kill" -> "OK: killing emulator, bye bye"
      "restart" -> {
        Thread { device.reboot() }.start()
        "OK"
      }
      "avd" ->
        when (words.getOrNull(1)) {
          "name" -> "${device.config.avdName}\nOK"
          "id" -> "${device.config.avdName}\nOK"
          "path" -> "$avdPath\nOK"
          "discoverypath" -> discoveryPath()?.let { "$it\nOK" } ?: "KO: no discovery file"
          "status" -> "virtual device is running\nOK"
          "restart" -> {
            Thread { device.reboot() }.start()
            "OK"
          }
          else -> "KO: avd ${words.getOrNull(1) ?: ""} is not supported by the simulator"
        }
      "fold" -> {
        device
          .simulator()
          .request("fold", "value" to JsonPrimitive("close"), "durationMs" to JsonPrimitive(0))
        onPostureChanged("closed")
        "OK"
      }
      "unfold" -> {
        device
          .simulator()
          .request("fold", "value" to JsonPrimitive("open"), "durationMs" to JsonPrimitive(0))
        onPostureChanged("flat")
        "OK"
      }
      "posture" -> posture(words.drop(1))
      "resize-display" -> resizeDisplay(words.drop(1))
      "geo" ->
        when (words.getOrNull(1)) {
          "fix" ->
            if (words.size < 4)
              "KO: usage: geo fix <longitude> <latitude> [<altitude> [<satellites> [<velocity>]]]"
            else {
              val args = buildList {
                add("lng" to JsonPrimitive(words[2].toDouble()))
                add("lat" to JsonPrimitive(words[3].toDouble()))
                words.getOrNull(4)?.toDoubleOrNull()?.let { add("altitude" to JsonPrimitive(it)) }
                // The console's velocity is in knots, as the emulator's.
                words.getOrNull(6)?.toDoubleOrNull()?.let {
                  add("speed" to JsonPrimitive(it * KNOT_MPS))
                }
              }
              device.simulator().request("location", *args.toTypedArray())
              "OK"
            }
          "nmea" -> {
            val fix = words.getOrNull(2)?.let(::nmeaFix)
            if (fix == null) "KO: usage: geo nmea <\$GPGGA or \$GPRMC sentence with a fix>"
            else {
              device.simulator().request("location", *fix.toList().toTypedArray())
              "OK"
            }
          }
          else -> "KO: usage: geo fix <longitude> <latitude> … | geo nmea <sentence>"
        }
      "power" -> power(words.drop(1))
      "rotate" -> {
        device.simulator().request("rotate")
        "OK"
      }
      "sms" -> sms(words.drop(1))
      "finger" -> finger(words.drop(1))
      "sensor" -> sensor(words.drop(1))
      "physics" -> physics(words.drop(1))
      "network" -> network(words.drop(1))
      "gsm" -> gsm(words.drop(1))
      "multidisplay" -> multidisplay(words.drop(1))
      "screenrecord" -> screenrecord(words.drop(1))
      "event" -> event(words.drop(1))
      else -> "KO: unknown command, try 'help'"
    }

  private fun currentPostureName(): String {
    val info = device.simulator().request("display", "settleMs" to JsonPrimitive(0))
    val hinge = info["hinge"] as? JsonObject
    val fold = info["fold"] as? JsonObject
    val raw =
      hinge?.get("posture")?.jsonPrimitive?.contentOrNull
        ?: fold?.get("posture")?.jsonPrimitive?.contentOrNull
        ?: "none"
    return if (raw == "shut") "closed" else raw
  }

  private fun sendPosture(mapped: String) {
    when (mapped) {
      "closed",
      "flipped",
      "tent" ->
        device
          .simulator()
          .request("fold", "value" to JsonPrimitive("close"), "durationMs" to JsonPrimitive(0))
      "half-opened" ->
        device
          .simulator()
          .request("fold", "value" to JsonPrimitive("half"), "durationMs" to JsonPrimitive(0))
      "flat" ->
        device
          .simulator()
          .request("fold", "value" to JsonPrimitive("open"), "durationMs" to JsonPrimitive(0))
      else -> device.simulator().request("posture", "value" to JsonPrimitive(mapped))
    }
    onPostureChanged(mapped)
  }

  private fun posture(args: List<String>): String {
    if (args.isEmpty()) {
      return "${currentPostureName()}\nOK"
    }
    val mapped =
      mapPosture(args[0])
        ?: return "KO: unknown posture '${args[0]}' (1/closed, 2/half-opened, 3/opened, book, tabletop)"
    sendPosture(mapped)
    return "OK"
  }

  private fun resizeDisplay(args: List<String>): String {
    val raw =
      args.firstOrNull()?.lowercase()
        ?: return "KO: usage: resize-display <0|1|2|3|phone|foldable|tablet|desktop>"
    val preset =
      when (raw) {
        "0",
        "phone" -> "phone"
        "1",
        "foldable" -> "foldable"
        "2",
        "tablet" -> "tablet"
        "3",
        "desktop" -> "desktop"
        else -> return "KO: unknown display mode '$raw' (0/phone, 1/foldable, 2/tablet, 3/desktop)"
      }
    device.simulator().request("device", "value" to JsonPrimitive(preset))
    return "OK"
  }

  private fun power(args: List<String>): String =
    when (args.firstOrNull()) {
      "display" -> {
        val b = device.simulator().request("battery", "settleMs" to JsonPrimitive(0))
        val plugged = b["plugged"]?.jsonPrimitive?.contentOrNull ?: "none"
        val status = b["status"]?.jsonPrimitive?.contentOrNull ?: "unknown"
        val health = b["health"]?.jsonPrimitive?.contentOrNull ?: "good"
        val present = b["present"]?.jsonPrimitive?.booleanOrNull ?: true
        val level = b["level"]?.jsonPrimitive?.intOrNull ?: 100
        buildString {
          appendLine("AC: ${if (plugged == "ac") "online" else "offline"}")
          appendLine("status: ${status.replaceFirstChar { it.uppercase() }}")
          appendLine("health: ${health.replaceFirstChar { it.uppercase() }}")
          appendLine("present: $present")
          appendLine("capacity: $level")
          append("OK")
        }
      }
      "capacity" -> {
        val level = args.getOrNull(1)?.toIntOrNull() ?: return "KO: usage: power capacity <0-100>"
        device.simulator().request("battery", "level" to JsonPrimitive(level))
        "OK"
      }
      "ac",
      "usb",
      "wireless" -> {
        val charger = args[0]
        val on = parseOnOff(args.getOrNull(1)) ?: return "KO: usage: power $charger <on|off>"
        device
          .simulator()
          .request("battery", "plugged" to JsonPrimitive(if (on) charger else "none"))
        "OK"
      }
      "status" -> {
        val status =
          args.getOrNull(1)
            ?: return "KO: usage: power status <unknown|charging|discharging|not-charging|full>"
        device.simulator().request("battery", "status" to JsonPrimitive(status))
        "OK"
      }
      "health" -> {
        val health =
          args.getOrNull(1)
            ?: return "KO: usage: power health <unknown|good|overheat|dead|overvoltage|failure>"
        device.simulator().request("battery", "health" to JsonPrimitive(health))
        "OK"
      }
      "present" -> {
        val present =
          parseOnOff(args.getOrNull(1)) ?: return "KO: usage: power present <true|false>"
        device.simulator().request("battery", "present" to JsonPrimitive(present))
        "OK"
      }
      else -> "KO: power ${args.firstOrNull() ?: ""} is not supported by the simulator"
    }

  private fun sms(args: List<String>): String {
    if (args.firstOrNull() != "send" || args.size < 3) {
      return "KO: usage: sms send <senderPhoneNumber> <textmessage>"
    }
    val sender = args[1]
    val text = args.drop(2).joinToString(" ").unescapeConsoleText()
    device
      .simulator()
      .request("sms", "from" to JsonPrimitive(sender), "body" to JsonPrimitive(text))
    return "OK"
  }

  private fun smsSend(line: String): String {
    val match =
      Regex("""^sms\s+send\s+(\S+)\s+(.+)$""").find(line.trim())
        ?: return "KO: usage: sms send <senderPhoneNumber> <textmessage>"
    val sender = match.groupValues[1]
    val text = match.groupValues[2].unescapeConsoleText()
    device
      .simulator()
      .request("sms", "from" to JsonPrimitive(sender), "body" to JsonPrimitive(text))
    return "OK"
  }

  private fun finger(args: List<String>): String =
    when (args.firstOrNull()) {
      "touch" -> {
        val id = args.getOrNull(1)?.toIntOrNull() ?: return "KO: usage: finger touch <finger_id>"
        val answer = if (id > 0) "succeed" else "fail"
        try {
          device.simulator().request("biometric", "answer" to JsonPrimitive(answer))
        } catch (e: SimulatorLink.SimulatorError) {
          if (e.message?.contains("no biometric prompt is waiting") != true) throw e
        }
        "OK"
      }
      "remove" -> "OK"
      else -> "KO: usage: finger <touch <id>|remove>"
    }

  private fun sensor(args: List<String>): String =
    when (args.firstOrNull()) {
      "status" -> {
        val reply = device.simulator().request("sensor", "settleMs" to JsonPrimitive(0))
        val text = reply["output"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (text.isEmpty()) "OK" else "$text\nOK"
      }
      "get" -> {
        val name = args.getOrNull(1) ?: return "KO: usage: sensor get <sensor-name>"
        val reply =
          device
            .simulator()
            .request("sensor", "name" to JsonPrimitive(name), "settleMs" to JsonPrimitive(0))
        val text = reply["output"]?.jsonPrimitive?.contentOrNull ?: name
        "$text\nOK"
      }
      "set" -> {
        val name = args.getOrNull(1) ?: return "KO: usage: sensor set <sensor-name> <v0[:v1[:v2]]>"
        val rawVals =
          args.getOrNull(2) ?: return "KO: usage: sensor set <sensor-name> <v0[:v1[:v2]]>"
        val values = parseColonNumbers(rawVals) ?: return "KO: invalid sensor values '$rawVals'"
        device
          .simulator()
          .request(
            "sensor",
            "name" to JsonPrimitive(name),
            "values" to JsonArray(values.map(::JsonPrimitive)),
          )
        "OK"
      }
      else -> "KO: usage: sensor <status|get <name>|set <name> <v0[:v1[:v2]]>>"
    }

  private fun physics(args: List<String>): String =
    when (args.firstOrNull()) {
      "get" -> {
        val name = args.getOrNull(1)?.lowercase() ?: return "KO: usage: physics get <name>"
        when (name) {
          "posture" -> "posture = ${currentPostureName()}\nOK"
          "rotation" -> {
            val info = device.simulator().request("display", "settleMs" to JsonPrimitive(0))
            val r = info["rotation"]?.jsonPrimitive?.intOrNull ?: 0
            "rotation = 0:0:$r\nOK"
          }
          else -> {
            val reply =
              device
                .simulator()
                .request("sensor", "name" to JsonPrimitive(name), "settleMs" to JsonPrimitive(0))
            val text = reply["output"]?.jsonPrimitive?.contentOrNull ?: name
            "$text\nOK"
          }
        }
      }
      "set" -> {
        val name =
          args.getOrNull(1)?.lowercase() ?: return "KO: usage: physics set <name> <v0[:v1[:v2]]>"
        val rawVals = args.getOrNull(2) ?: return "KO: usage: physics set <name> <v0[:v1[:v2]]>"
        val values = parseColonNumbers(rawVals) ?: return "KO: invalid physics values '$rawVals'"
        when (name) {
          "posture" -> {
            val mapped = mapPosture(values[0].toInt().toString()) ?: "flat"
            sendPosture(mapped)
          }
          "hinge-angle0",
          "hinge-angle1",
          "hinge-angle2",
          "hinge-angle" -> {
            val angle = values[0]
            device
              .simulator()
              .request(
                "fold",
                "angle" to JsonPrimitive(angle),
                "durationMs" to JsonPrimitive(0),
              )
            val derived =
              when {
                angle < 30.0 -> "closed"
                angle < 150.0 -> "half-opened"
                else -> "flat"
              }
            onHingeAngleChanged(derived, angle.toFloat())
          }
          "rotation" -> {
            val z = values.getOrNull(2) ?: values[0]
            val quarters = Math.floorMod(Math.round(z / 90.0).toInt(), 4)
            device.simulator().request("rotate", "value" to JsonPrimitive(quarters * 90))
          }
          "heart-rate" -> {
            device
              .simulator()
              .request(
                "sensor",
                "name" to JsonPrimitive("heart-rate"),
                "values" to JsonArray(listOf(JsonPrimitive(values[0]))),
              )
            runCatching {
              device.simulator().request("health", "heartRate" to JsonPrimitive(values[0]))
            }
          }
          "wrist-tilt" -> {
            if (values[0] != 0.0) device.simulator().request("tilt")
          }
          else -> {
            device
              .simulator()
              .request(
                "sensor",
                "name" to JsonPrimitive(name),
                "values" to JsonArray(values.map(::JsonPrimitive)),
              )
          }
        }
        "OK"
      }
      else -> "KO: usage: physics <get <name>|set <name> <v0[:v1[:v2]]>>"
    }

  private fun network(args: List<String>): String =
    when (args.firstOrNull()) {
      "status" -> {
        val state = device.simulator().request("network", "settleMs" to JsonPrimitive(0))
        val mode = state["mode"]?.jsonPrimitive?.contentOrNull ?: "wifi"
        val latency = state["latencyMs"]?.jsonPrimitive?.intOrNull ?: 0
        val kbps = state["kbps"]?.jsonPrimitive?.intOrNull ?: 0
        "Current network status:\n  mode: $mode\n  latency: ${latency}ms\n  speed: ${kbps}kbps\nOK"
      }
      "delay" -> {
        val spec = args.getOrNull(1)?.lowercase() ?: return "KO: usage: network delay <profile|ms>"
        val ms =
          when (spec) {
            "none",
            "full",
            "lte" -> 0L
            "gprs" -> 500L
            "edge" -> 300L
            "umts" -> 100L
            "hsdpa" -> 50L
            "evdo" -> 80L
            else ->
              spec.substringBefore(':').toLongOrNull() ?: return "KO: invalid network delay '$spec'"
          }
        device.simulator().request("network", "latencyMs" to JsonPrimitive(ms))
        "OK"
      }
      "speed" -> {
        val spec =
          args.getOrNull(1)?.lowercase() ?: return "KO: usage: network speed <profile|kbps>"
        val kbps =
          when (spec) {
            "full" -> 0L
            "gsm" -> 14L
            "hscsd" -> 43L
            "gprs" -> 80L
            "edge" -> 236L
            "umts" -> 384L
            "hsdpa" -> 14_400L
            "lte" -> 100_000L
            "evdo" -> 2_400L
            else -> {
              val parts = spec.split(':')
              val up = parts[0].toLongOrNull() ?: return "KO: invalid network speed '$spec'"
              if (parts.size > 1) parts[1].toLongOrNull() ?: up else up
            }
          }
        device.simulator().request("network", "kbps" to JsonPrimitive(kbps))
        "OK"
      }
      else -> "KO: usage: network <status|delay <spec>|speed <spec>>"
    }

  private fun gsm(args: List<String>): String =
    when (args.firstOrNull()) {
      "status" -> {
        val state = device.simulator().request("network", "settleMs" to JsonPrimitive(0))
        val data = state["data"]?.jsonPrimitive?.booleanOrNull ?: true
        "gsm data state: ${if (data) "home" else "unregistered"}\nOK"
      }
      "data" -> {
        val state =
          args.getOrNull(1)?.lowercase()
            ?: return "KO: usage: gsm data <home|roaming|on|off|unregistered|denied>"
        val enabled =
          when (state) {
            "home",
            "roaming",
            "on" -> true
            "off",
            "unregistered",
            "denied",
            "searching" -> false
            else -> return "KO: unknown gsm data state '$state'"
          }
        device.simulator().request("network", "data" to JsonPrimitive(enabled))
        "OK"
      }
      "call" -> {
        val number = args.getOrNull(1) ?: return "KO: usage: gsm call <phonenumber>"
        phoneOutcome(device.phoneCalls.initCall(number), "call", number)
      }
      "accept" -> {
        val number = args.getOrNull(1) ?: return "KO: usage: gsm accept <phonenumber>"
        phoneOutcome(device.phoneCalls.accept(number), "accept", number)
      }
      "hold" -> {
        val number = args.getOrNull(1) ?: return "KO: usage: gsm hold <phonenumber>"
        phoneOutcome(device.phoneCalls.hold(number), "hold", number)
      }
      "cancel" -> {
        val number = args.getOrNull(1) ?: return "KO: usage: gsm cancel <phonenumber>"
        phoneOutcome(device.phoneCalls.cancel(number), "cancel", number)
      }
      "list" -> {
        val calls = device.phoneCalls.list()
        val lines =
          calls.joinToString("\n") { "inbound from ${it.number} : ${it.state.consoleLabel}" }
        if (lines.isEmpty()) "OK" else "$lines\nOK"
      }
      else -> "KO: usage: gsm <status|data <state>|call|accept|hold|cancel|list>"
    }

  private fun phoneOutcome(outcome: PhoneCalls.Outcome, action: String, number: String): String =
    when (outcome) {
      PhoneCalls.Outcome.OK -> "OK"
      PhoneCalls.Outcome.BAD_NUMBER -> "KO: bad phone number '$number'"
      PhoneCalls.Outcome.INVALID_ACTION -> "KO: cannot $action '$number' in current call state"
    }

  private fun multidisplay(args: List<String>): String =
    when (args.firstOrNull()) {
      "add" -> {
        val clientId = args.getOrNull(1)?.toIntOrNull()
        val widthPx = args.getOrNull(2)?.toIntOrNull()
        val heightPx = args.getOrNull(3)?.toIntOrNull()
        val dpi = args.getOrNull(4)?.toIntOrNull()
        if (
          clientId == null ||
            clientId <= 0 ||
            widthPx == null ||
            heightPx == null ||
            dpi == null ||
            dpi <= 0
        ) {
          return "KO: usage: multidisplay add <id> <width> <height> <dpi> [<flag>]"
        }
        val widthDp = maxOf(1, widthPx * 160 / dpi)
        val heightDp = maxOf(1, heightPx * 160 / dpi)
        val updatedExisting =
          if (device.displayIds.hasClientId(clientId)) {
            runCatching {
                device
                  .simulator()
                  .request(
                    "displays",
                    "action" to JsonPrimitive("change"),
                    "display" to JsonPrimitive(device.displayIds.toSimulatorId(clientId)),
                    "widthDp" to JsonPrimitive(widthDp),
                    "heightDp" to JsonPrimitive(heightDp),
                    "density" to JsonPrimitive(dpi),
                  )
                true
              }
              .getOrDefault(false)
          } else {
            false
          }
        if (!updatedExisting) {
          val added =
            device
              .simulator()
              .request(
                "displays",
                "action" to JsonPrimitive("add"),
                "widthDp" to JsonPrimitive(widthDp),
                "heightDp" to JsonPrimitive(heightDp),
                "density" to JsonPrimitive(dpi),
              )
          val simId = added["id"]?.jsonPrimitive?.intOrNull
          if (simId != null && simId != 0) {
            device.displayIds.bind(clientId, simId)
          }
        }
        "OK"
      }
      "del" -> {
        val id = args.getOrNull(1)?.toIntOrNull() ?: return "KO: usage: multidisplay del <id>"
        val simId = device.displayIds.toSimulatorId(id)
        device
          .simulator()
          .request(
            "displays",
            "action" to JsonPrimitive("remove"),
            "display" to JsonPrimitive(simId),
          )
        device.displayIds.unbindClient(id)
        "OK"
      }
      else -> "KO: usage: multidisplay <add <id> <w> <h> <dpi>|del <id>>"
    }

  private fun screenrecord(args: List<String>): String {
    if (args.firstOrNull() != "screenshot" || args.size < 2) {
      return "KO: usage: screenrecord screenshot <directory-or-file>"
    }
    val rawTarget = File(args[1])
    val file =
      if (rawTarget.name.endsWith(".png", ignoreCase = true)) rawTarget
      else File(rawTarget, "screenshot.png")
    file.parentFile?.mkdirs()
    val result = device.simulator().request("screenshot", "square" to JsonPrimitive(true))
    val encoded =
      (result["png"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return "KO: screenshot failed"
    file.writeBytes(Base64.getDecoder().decode(encoded))
    return "OK"
  }

  private fun eventText(line: String): String {
    val match =
      Regex("""^event\s+text\s+(.+)$""").find(line.trim())
        ?: return "KO: usage: event text <message>"
    val text = match.groupValues[1].unescapeConsoleText()
    device.simulator().request("text", "text" to JsonPrimitive(text))
    return "OK"
  }

  private fun event(args: List<String>): String =
    when (args.firstOrNull()) {
      "send" -> {
        val spec = args.getOrNull(1) ?: return "KO: usage: event send <type>:<code>:<value>"
        val parts = spec.split(':')
        if (parts.size != 3) return "KO: usage: event send <type>:<code>:<value>"
        val type = parseLinuxEventType(parts[0])
        val code = parts[1].toIntOrNull() ?: parseLinuxEventCode(parts[1])
        val value = parts[2].toIntOrNull() ?: return "KO: invalid event value '${parts[2]}'"
        when (type) {
          EV_SW -> {
            if (code == SW_LID) {
              sendPosture(if (value != 0) "closed" else "flat")
            }
          }
          EV_KEY -> {
            if (value == 0) {
              linuxKeyToAndroid(code)?.let { key ->
                device.simulator().request("key", "key" to JsonPrimitive(key))
              }
            }
          }
        }
        "OK"
      }
      else -> "KO: usage: event <text <message>|send <type>:<code>:<value>>"
    }

  override fun close() {
    runCatching { server.close() }
    for (client in clients) runCatching { client.close() }
    clients.clear()
  }

  companion object {
    const val KNOT_MPS = 0.514444

    /**
     * A `location` command's fields from one NMEA 0183 sentence, as the emulator's `geo nmea`
     * takes: `$GPGGA` (position and altitude) or `$GPRMC` (position, speed over ground in knots and
     * course); null for any other sentence or one without a valid fix.
     */
    fun nmeaFix(sentence: String): Map<String, JsonPrimitive>? {
      val fields = sentence.substringBefore('*').split(',')
      val type = fields.firstOrNull()?.removePrefix("$")?.takeLast(3) ?: return null
      fun coord(value: String?, hemi: String?, degreeDigits: Int): Double? {
        if (value.isNullOrEmpty() || value.length < degreeDigits) return null
        val deg = value.substring(0, degreeDigits).toDoubleOrNull() ?: return null
        val min = value.substring(degreeDigits).toDoubleOrNull() ?: return null
        val v = deg + min / 60.0
        return if (hemi == "S" || hemi == "W") -v else v
      }
      val out = LinkedHashMap<String, JsonPrimitive>()
      when (type) {
        "GGA" -> {
          if ((fields.getOrNull(6)?.toIntOrNull() ?: 0) == 0) return null
          out["lat"] =
            JsonPrimitive(coord(fields.getOrNull(2), fields.getOrNull(3), 2) ?: return null)
          out["lng"] =
            JsonPrimitive(coord(fields.getOrNull(4), fields.getOrNull(5), 3) ?: return null)
          fields.getOrNull(9)?.toDoubleOrNull()?.let { out["altitude"] = JsonPrimitive(it) }
        }
        "RMC" -> {
          if (fields.getOrNull(2) != "A") return null
          out["lat"] =
            JsonPrimitive(coord(fields.getOrNull(3), fields.getOrNull(4), 2) ?: return null)
          out["lng"] =
            JsonPrimitive(coord(fields.getOrNull(5), fields.getOrNull(6), 3) ?: return null)
          fields.getOrNull(7)?.toDoubleOrNull()?.let { out["speed"] = JsonPrimitive(it * KNOT_MPS) }
          fields.getOrNull(8)?.toDoubleOrNull()?.let { out["bearing"] = JsonPrimitive(it) }
        }
        else -> return null
      }
      return out
    }

    internal const val EV_KEY = 1
    internal const val EV_SW = 5
    internal const val SW_LID = 0

    private const val MAX_CONSECUTIVE_FAILURES = 5
    private val UNAUTHENTICATED_COMMANDS = setOf("help", "help-verbose", "ping", "quit", "exit")
    private val HTTP_METHOD_PREFIXES =
      listOf("GET ", "POST ", "PUT ", "HEAD ", "OPTIONS ", "PATCH ", "DELETE ")

    private fun isHttpRequestLine(raw: String): Boolean = HTTP_METHOD_PREFIXES.any {
      raw.startsWith(it, ignoreCase = true)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
      MessageDigest.isEqual(
        a.toByteArray(StandardCharsets.UTF_8),
        b.toByteArray(StandardCharsets.UTF_8),
      )

    private fun generateToken(): String =
      Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(ByteArray(12).also { SecureRandom().nextBytes(it) })

    private fun loadOrCreateAuthToken(home: File): String =
      runCatching { ensureAuthToken(home).readText(StandardCharsets.UTF_8).trim() }
        .getOrNull()
        ?.takeIf { it.isNotEmpty() } ?: generateToken()

    /**
     * Ensures `~/.emulator_console_auth_token` exists (creating one with owner-only permissions if
     * absent, never modifying an existing file). `adb emu` requires this file to send an `auth`
     * line; without it, `adb emu` still consumes two `OK` blocks and discards the command reply.
     */
    fun ensureAuthToken(home: File = File(System.getProperty("user.home"))): File {
      val tokenFile = File(home, ".emulator_console_auth_token")
      if (tokenFile.exists() && tokenFile.length() > 0L) return tokenFile
      home.mkdirs()
      val token = generateToken()
      val parent = home.toPath()
      val tmp =
        try {
          Files.createTempFile(
            parent,
            ".emulator_console_auth_token.",
            ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
          )
        } catch (_: UnsupportedOperationException) {
          Files.createTempFile(parent, ".emulator_console_auth_token.", ".tmp")
        }
      try {
        Files.writeString(tmp, "$token\n", StandardCharsets.UTF_8)
        if (tokenFile.exists() && tokenFile.length() == 0L) {
          Files.deleteIfExists(tokenFile.toPath())
        }
        try {
          Files.createLink(tokenFile.toPath(), tmp)
        } catch (_: FileAlreadyExistsException) {
          // Another process won the race; keep its token file.
        } catch (_: UnsupportedOperationException) {
          try {
            Files.move(tmp, tokenFile.toPath())
          } catch (_: FileAlreadyExistsException) {
            // Another process won the race; keep its token file.
          }
        } finally {
          runCatching { Files.deleteIfExists(tmp) }
        }
      } catch (e: Exception) {
        runCatching { Files.deleteIfExists(tmp) }
        throw e
      }
      return tokenFile
    }

    internal fun mapPosture(raw: String): String? =
      when (raw.trim().lowercase().replace('_', '-')) {
        "0",
        "unknown",
        "none" -> "none"
        "1",
        "closed",
        "folded" -> "closed"
        "2",
        "half-opened",
        "half",
        "halfopened" -> "half-opened"
        "3",
        "opened",
        "open",
        "flat",
        "unfolded" -> "flat"
        "4",
        "flipped" -> "flipped"
        "5",
        "tent" -> "tent"
        "book" -> "book"
        "tabletop" -> "tabletop"
        else -> null
      }

    internal fun parseOnOff(raw: String?): Boolean? =
      when (raw?.lowercase()) {
        "on",
        "true",
        "1",
        "yes" -> true
        "off",
        "false",
        "0",
        "no" -> false
        else -> null
      }

    internal fun parseColonNumbers(raw: String): List<Double>? {
      val parts = raw.split(':')
      if (parts.isEmpty()) return null
      val out = ArrayList<Double>(parts.size)
      for (part in parts) {
        out += part.toDoubleOrNull() ?: return null
      }
      return out
    }

    internal fun parseLinuxEventType(raw: String): Int =
      raw.toIntOrNull()
        ?: when (raw.uppercase()) {
          "EV_KEY" -> EV_KEY
          "EV_SW" -> EV_SW
          else -> -1
        }

    internal fun parseLinuxEventCode(raw: String): Int =
      when (raw.uppercase()) {
        "SW_LID" -> SW_LID
        "KEY_POWER" -> 116
        "KEY_HOME" -> 102
        "KEY_BACK" -> 158
        "KEY_VOLUMEUP" -> 115
        "KEY_VOLUMEDOWN" -> 114
        "KEY_MUTE" -> 113
        "KEY_MENU" -> 139
        "KEY_UP" -> 103
        "KEY_DOWN" -> 108
        "KEY_LEFT" -> 105
        "KEY_RIGHT" -> 106
        "KEY_ENTER" -> 28
        else -> -1
      }

    internal fun linuxKeyToAndroid(code: Int): String? =
      when (code) {
        116 -> "POWER"
        102,
        172 -> "HOME"
        158 -> "BACK"
        115 -> "VOLUME_UP"
        114 -> "VOLUME_DOWN"
        113 -> "VOLUME_MUTE"
        139 -> "MENU"
        103 -> "DPAD_UP"
        108 -> "DPAD_DOWN"
        105 -> "DPAD_LEFT"
        106 -> "DPAD_RIGHT"
        28 -> "ENTER"
        1 -> "ESCAPE"
        14 -> "DEL"
        15 -> "TAB"
        else -> null
      }

    private fun String.unescapeConsoleText(): String =
      replace("\\n", "\n").replace("\\r", "\r").replace("\\t", "\t").replace("\\\\", "\\")
  }
}
