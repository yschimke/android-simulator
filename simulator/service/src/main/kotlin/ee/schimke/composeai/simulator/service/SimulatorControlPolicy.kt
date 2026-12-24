package ee.schimke.composeai.simulator.service

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Which `android-simulator --control stdio` commands a client of this server may send, and with
 * what arguments. The simulator's own channel is an operator's: it writes files where it is told
 * (`screenshot path`, `hierarchy path`, `snapshotData to`), reads host files (`files push`, `pick
 * files`, `update apk`), runs `shell`, and exits on `quit`. None of that may reach a browser.
 *
 * So the policy is an allowlist, not a denylist: a command is forwarded only when this file names
 * it for the caller's [Tier], and then only with the arguments named for it, each type- and
 * range-checked. Anything else in the message is dropped, never passed through. No argument a
 * command keeps is a host path. The `device` a paired session routes by is checked against the
 * session's devices and set by the server, not copied.
 *
 * Results and events go the other way through [redact], which removes host paths.
 */
object SimulatorControlPolicy {
  /** Who is driving. */
  enum class Tier(val id: String) {
    /** A person in the viewer or an embed: input, and reading what is on screen. */
    VIEWER("viewer"),

    /** The operator, or an agent with the admin token: [VIEWER] plus app and device state. */
    OPERATOR("operator"),
  }

  sealed interface Decision {
    /** The command to send, rebuilt from its allowed arguments; [device] routes it. */
    data class Allowed(val cmd: String, val device: SimulatorDevice, val command: JsonObject) :
      Decision

    data class Refused(val reason: String) : Decision
  }

  /** Argument shapes. */
  private sealed interface Arg {
    fun check(value: JsonElement): JsonElement?

    data class Num(val min: Double, val max: Double) : Arg {
      override fun check(value: JsonElement): JsonElement? {
        val d = (value as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull ?: return null
        return if (d.isFinite() && d in min..max) JsonPrimitive(d) else null
      }
    }

    data class Whole(val min: Long, val max: Long) : Arg {
      companion object {
        /** 2^53: every whole number up to it is a double exactly. */
        const val MAX_EXACT = 9_007_199_254_740_992.0
      }

      override fun check(value: JsonElement): JsonElement? {
        val p = (value as? JsonPrimitive)?.takeIf { !it.isString } ?: return null
        // A whole number written as a double (`5.0`) counts, but only one a double holds exactly:
        // `1e20` would saturate to Long.MAX_VALUE, so it is not one (a Num may take it unchanged).
        val l =
          p.longOrNull
            ?: p.doubleOrNull
              ?.takeIf { it == Math.floor(it) && Math.abs(it) <= MAX_EXACT }
              ?.toLong()
            ?: return null
        return if (l in min..max) JsonPrimitive(l) else null
      }
    }

    data class Text(val maxLength: Int, val oneOf: Set<String>? = null) : Arg {
      override fun check(value: JsonElement): JsonElement? {
        val s = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
        if (s.length > maxLength || s.any { it == '\u0000' }) return null
        if (oneOf != null && s !in oneOf) return null
        return JsonPrimitive(s)
      }
    }

    data object Flag : Arg {
      override fun check(value: JsonElement): JsonElement? =
        (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull?.let(::JsonPrimitive)
    }

    data class Many(val item: Arg, val maxItems: Int) : Arg {
      override fun check(value: JsonElement): JsonElement? {
        val array = value as? JsonArray ?: return null
        if (array.size > maxItems) return null
        return JsonArray(array.map { item.check(it) ?: return null })
      }
    }

    data class OneOrMany(val item: Arg, val maxItems: Int) : Arg {
      override fun check(value: JsonElement): JsonElement? =
        if (value is JsonArray) Many(item, maxItems).check(value) else item.check(value)
    }

    /** Text matching [pattern] whole, at most [maxLength] long. */
    data class Matching(val pattern: Regex, val maxLength: Int) : Arg {
      override fun check(value: JsonElement): JsonElement? {
        val s = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
        return if (s.length <= maxLength && pattern.matches(s)) JsonPrimitive(s) else null
      }
    }

    /**
     * Bytes, as the simulator takes them: hex (`"0a1b"`), `{"text": …}`, `{"base64": …}` or an
     * array of 0..255, at most [maxBytes].
     */
    data class Bytes(val maxBytes: Int) : Arg {
      override fun check(value: JsonElement): JsonElement? =
        when (value) {
          is JsonPrimitive -> Matching(HEX, maxBytes * 2).check(value)
          is JsonArray -> Many(Whole(0, 255), maxBytes).check(value)
          is JsonObject -> {
            val text = value["text"]?.let { Text(maxBytes).check(it) }
            val base64 = value["base64"]?.let { Matching(BASE64, (maxBytes + 2) / 3 * 4).check(it) }
            when {
              value.size != 1 -> null
              text != null -> JsonObject(mapOf("text" to text))
              base64 != null -> JsonObject(mapOf("base64" to base64))
              else -> null
            }
          }
          else -> null
        }
    }

    /** An object whose keys match [key] and whose values are [value]s, at most [maxEntries]. */
    data class MapOf(val key: Regex, val value: Arg, val maxEntries: Int) : Arg {
      override fun check(value: JsonElement): JsonElement? {
        val obj = value as? JsonObject ?: return null
        if (obj.size > maxEntries) return null
        return JsonObject(
          obj.entries.associate { (k, v) ->
            if (k.length > 64 || !key.matches(k)) return null
            k to (this.value.check(v) ?: return null)
          },
        )
      }
    }

    /** A number, a flag or short text: one control's value, which the simulator range-checks. */
    data object Scalar : Arg {
      override fun check(value: JsonElement): JsonElement? =
        Num(-1e12, 1e12).check(value) ?: Flag.check(value) ?: Text(200).check(value)
    }

    /** The first of [options] the value passes. */
    data class Either(val options: List<Arg>) : Arg {
      override fun check(value: JsonElement): JsonElement? = options.firstNotNullOfOrNull {
        it.check(value)
      }
    }

    data class Obj(val fields: Map<String, Arg>) : Arg {
      override fun check(value: JsonElement): JsonElement? {
        val obj = value as? JsonObject ?: return null
        val out = LinkedHashMap<String, JsonElement>()
        for ((k, v) in obj) {
          val spec = fields[k] ?: continue
          if (v is JsonNull) continue
          out[k] = spec.check(v) ?: return null
        }
        return JsonObject(out)
      }
    }
  }

  /** Any JSON object, at most [maxChars] of it: what the simulator hands an app as data. */
  private data class AnyObject(val maxChars: Int) : Arg {
    override fun check(value: JsonElement): JsonElement? =
      (value as? JsonObject)?.takeIf { it.toString().length <= maxChars }
  }

  private data class Spec(
    val tier: Tier,
    val args: Map<String, Arg> = emptyMap(),
    /** Only on these devices; null means any. */
    val devices: Set<SimulatorDevice>? = null,
    /** Arguments only the operator may add, such as a size that changes what a session costs. */
    val operatorArgs: Map<String, Arg> = emptyMap(),
    /**
     * Arguments sent to the simulator under another name: for one the envelope's own keys (`type`,
     * `id`, `device`) would otherwise take.
     */
    val renames: Map<String, String> = emptyMap(),
  )

  /** What the simulated on-device model says: text, calls to the app's functions, or an error. */
  private val GENAI_REPLY: Map<String, Arg> =
    mapOf(
      "text" to Arg.Text(8_000),
      "functionCalls" to
        Arg.Many(
          Arg.Obj(
            mapOf(
              "id" to Arg.Text(100),
              "name" to Arg.Text(200),
              "arguments" to AnyObject(8_000),
            ),
          ),
          8,
        ),
      "finishReason" to Arg.Text(6, setOf("stop", "length")),
      "error" to Arg.Matching(Regex("[A-Z_]{1,64}"), 64),
      "message" to Arg.Text(500),
    )

  /**
   * The simulated on-device model. Never its `endpoint`: the simulator would call whatever address
   * it is given. This server's own is `SIM_GENAI_URL` ([SimulatorSharedModel]).
   */
  private val GENAI: Map<String, Arg> =
    GENAI_REPLY +
      mapOf(
        "op" to Arg.Text(8, setOf("state", "requests", "request", "respond", "clear")),
        "status" to Arg.Text(12, setOf("unavailable", "downloadable", "downloading", "available")),
        "downloadOutcome" to Arg.Text(32),
        "modelName" to Arg.Text(64),
        "tokenLimit" to Arg.Whole(1, 1_000_000),
        "tokensPerSecond" to Arg.Whole(0, 1_000),
        "timeoutMs" to Arg.Whole(1, 600_000),
        "replies" to Arg.Many(Arg.Obj(GENAI_REPLY), 64),
        "rules" to
          Arg.Many(
            Arg.Obj(
              mapOf(
                "match" to Arg.Text(500),
                "after" to Arg.Text(200),
                "reply" to Arg.Obj(GENAI_REPLY),
              ),
            ),
            64,
          ),
        "promptId" to Arg.Whole(1, Int.MAX_VALUE.toLong()),
        "delta" to Arg.Text(8_000),
      )

  /** A display density: a bucket (`hdpi`), `<n>dpi`, or a number of dpi. */
  private val DENSITY =
    Arg.Either(
      listOf(
        Arg.Whole(72, 800),
        Arg.Matching(Regex("(ldpi|mdpi|tvdpi|hdpi|xhdpi|xxhdpi|xxxhdpi|[0-9]{2,3}dpi)"), 7),
      ),
    )

  /** A fold, as `posture` (and `resize`) take it. */
  private val FOLD =
    mapOf(
      "posture" to Arg.Text(11, setOf("none", "flat", "half-opened", "book", "tabletop")),
      "orientation" to Arg.Text(10, setOf("vertical", "horizontal")),
      "hingeDp" to Arg.Num(0.0, 100.0),
    )

  /** A coordinate in device pixels: generous, since a tablet or rotated display is wide. */
  private val COORD = Arg.Num(-1.0, 8192.0)

  /**
   * Which of the device's displays an input goes to: its own, or one a viewer shows beside it (a
   * phone's AI glasses). The simulator refuses a display the device does not have.
   */
  private val DISPLAY = mapOf("display" to Arg.Whole(0, 64))
  /** A finger's: a drag that began on the screen may run past its edges, as a long swipe does. */
  private val TOUCH_COORD = Arg.Num(-8192.0, 16384.0)
  private val TOUCH_TIME = Arg.Num(0.0, 1e12)

  /** The most fingers one `touch` names. */
  private const val TOUCH_POINTERS = 10

  /** The most samples one `touch` move carries in its `history`. */
  internal const val TOUCH_HISTORY = 32
  private val DURATION = Arg.Whole(0, 5_000)
  /**
   * What finds a node, as the simulator's `find` and `tap` take it (and the scenario runner's label
   * fallback and selectors send): whole or partial text and description, a resource id (a Compose
   * test tag), a class, whether it is clickable, and which match.
   */
  private val SELECTOR =
    mapOf(
      "text" to Arg.Text(200),
      "textContains" to Arg.Text(200),
      "desc" to Arg.Text(200),
      "descContains" to Arg.Text(200),
      "resourceId" to Arg.Text(200),
      "cls" to Arg.Text(200),
      "clickable" to Arg.Flag,
      "index" to Arg.Whole(0, 100),
    )

  /**
   * `key` names a person can press: navigation, editing, volume, power and a watch's buttons.
   * Letters are typed with `text`. `KEYCODE_` prefixes and lower case are accepted and normalised.
   */
  val KEYS: Set<String> =
    setOf(
      "BACK",
      "HOME",
      "ENTER",
      "DEL",
      "FORWARD_DEL",
      "TAB",
      "SPACE",
      "ESCAPE",
      "MENU",
      "DPAD_UP",
      "DPAD_DOWN",
      "DPAD_LEFT",
      "DPAD_RIGHT",
      "DPAD_CENTER",
      "MOVE_HOME",
      "MOVE_END",
      "PAGE_UP",
      "PAGE_DOWN",
      "VOLUME_UP",
      "VOLUME_DOWN",
      "VOLUME_MUTE",
      "POWER",
      "SLEEP",
      "WAKEUP",
      "STEM_PRIMARY",
      "STEM_1",
      "STEM_2",
      "STEM_3",
      "APP_SWITCH",
    )

  private val KEY = Arg.Text(32, KEYS)

  private val HEX = Regex("(?:[0-9a-fA-F]{2})*")
  private val BASE64 = Regex("[A-Za-z0-9+/]*={0,2}")

  /** A Bluetooth address, `AA:BB:CC:DD:EE:FF`. */
  private val ADDRESS = Arg.Matching(Regex("[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}"), 17)

  /** A 16-, 32- or 128-bit Bluetooth UUID. */
  private val UUID =
    Regex(
      "[0-9a-fA-F]{4}|[0-9a-fA-F]{8}|" +
        "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
    )
  private val UUID_ARG = Arg.Matching(UUID, 36)

  /** A characteristic's value or a notification's: small, as an ATT payload is. */
  private val GATT_BYTES = Arg.Bytes(512)

  private val GATT =
    Arg.Obj(
      mapOf(
        "services" to
          Arg.Many(
            Arg.Obj(
              mapOf(
                "uuid" to UUID_ARG,
                "characteristics" to
                  Arg.Many(
                    Arg.Obj(
                      mapOf(
                        "uuid" to UUID_ARG,
                        "properties" to
                          Arg.Many(
                            Arg.Text(
                              16,
                              setOf("read", "write", "writeNoResponse", "notify", "indicate"),
                            ),
                            5,
                          ),
                        "value" to GATT_BYTES,
                      ),
                    ),
                    32,
                  ),
              ),
            ),
            16,
          ),
      ),
    )

  /**
   * `bluetooth`: the adapter, BLE peripherals (with a GATT server each) and classic audio and
   * serial devices, as the simulator plays them. Operator-only: it puts devices in range and speaks
   * for them, which a viewer of someone else's app should not.
   */
  private val BLUETOOTH =
    mapOf(
      "op" to
        Arg.Text(
          16,
          setOf(
            "status",
            "enable",
            "disable",
            "request",
            "advertise",
            "found",
            "remove",
            "bond",
            "unbond",
            "connect",
            "battery",
            "rfcomm",
            "rfcommClose",
            "notify",
            "disconnect",
          ),
        ),
      "address" to ADDRESS,
      "name" to Arg.Text(100),
      "rssi" to Arg.Whole(-127, 20),
      "txPower" to Arg.Whole(-127, 20),
      "connectable" to Arg.Flag,
      "serviceUuids" to Arg.Many(UUID_ARG, 16),
      "serviceData" to Arg.MapOf(UUID, Arg.Bytes(64), 8),
      "manufacturerData" to Arg.MapOf(Regex("0[xX][0-9a-fA-F]{1,4}|[0-9]{1,5}"), Arg.Bytes(64), 8),
      "gatt" to GATT,
      "characteristic" to UUID_ARG,
      "value" to GATT_BYTES,
      "profiles" to Arg.Many(Arg.Text(4, setOf("a2dp", "hfp")), 2),
      "deviceClass" to Arg.Matching(Regex("[A-Za-z_]{1,40}"), 40),
      "uuids" to Arg.Many(UUID_ARG, 16),
      "rfcomm" to Arg.Many(UUID_ARG, 8),
      "socket" to Arg.Whole(0, 1_000_000),
      "battery" to Arg.Whole(0, 100),
      "level" to Arg.Whole(0, 100),
      "answer" to Arg.Text(6, setOf("accept", "reject")),
      "policy" to Arg.Text(6, setOf("accept", "reject", "ask")),
    )

  /**
   * A component as `ComponentName.unflattenFromString` reads it (`pkg/.Cls`, `pkg/pkg.Cls`) or a
   * class name alone: Java identifiers, dots and `$`, nothing an intent or a path could carry.
   */
  private val COMPONENT = Regex("[A-Za-z0-9_.$]+(/[A-Za-z0-9_.$]+)?")

  /** A host name, or an IPv6 address in brackets or not: `hosts` checks it fully. */
  private val HOST_NAME = Regex("\\[?[A-Za-z0-9.:-]+]?")

  /** A control panel's id and a control's key, as `ControlPanel` and `ControlSpec` define them. */
  private val CONTROL_PANEL = Arg.Matching(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}"), 40)
  private val CONTROL_KEY_PATTERN = Regex("[A-Za-z][A-Za-z0-9_]{0,39}")
  private val CONTROL_KEY = Arg.Matching(CONTROL_KEY_PATTERN, 40)

  /**
   * A store's name as the app's own storage commands take it (`prefs`, `datastore`, `db`): a file
   * name in its `shared_prefs/`, `files/datastore/` or `databases/` directory, or an in-memory
   * database's `:memory:` / `:memory:N`. Never a path: no `/`, and no leading dot, so it cannot
   * leave the directory it names a file in.
   */
  private val STORE_NAME =
    Arg.Matching(Regex(":memory:[0-9]{0,4}|[A-Za-z0-9_$@][A-Za-z0-9_.:@$+ -]{0,199}"), 200)

  /** A stored value to write: a number, a flag, text, or a string set. */
  private val STORE_VALUE =
    Arg.Either(
      listOf(
        Arg.Whole(Long.MIN_VALUE, Long.MAX_VALUE),
        Arg.Num(-1e300, 1e300),
        Arg.Flag,
        Arg.Text(100_000),
        Arg.Many(Arg.Text(10_000), 1_000),
      ),
    )

  /**
   * SQL for the `db` command, on the app's own database. Not a statement that reaches another file
   * (`ATTACH`, `VACUUM INTO`) or loads code (`load_extension`): the database is named by
   * [STORE_NAME], and SQL may not widen that.
   */
  private object Sql : Arg {
    private val FILE_STATEMENTS =
      Regex("\\b(attach|detach|vacuum|load_extension)\\b", RegexOption.IGNORE_CASE)

    override fun check(value: JsonElement): JsonElement? {
      val text = Arg.Text(20_000).check(value) ?: return null
      return if (FILE_STATEMENTS.containsMatchIn((text as JsonPrimitive).content)) null else text
    }
  }

  private val SPECS: Map<String, Spec> =
    mapOf(
      // Input, as a person gives it.
      "touch" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "action" to
              Arg.Text(11, setOf("down", "pointerDown", "move", "pointerUp", "up", "cancel")),
            "x" to TOUCH_COORD,
            "y" to TOUCH_COORD,
            // Several fingers: each one's place, and which of them went down or up.
            "pointers" to
              Arg.Many(
                Arg.Obj(mapOf("id" to Arg.Whole(0, 31), "x" to TOUCH_COORD, "y" to TOUCH_COORD)),
                TOUCH_POINTERS,
              ),
            "pointerIndex" to Arg.Whole(0, TOUCH_POINTERS - 1L),
            "display" to Arg.Whole(0, 64),
            // When the client saw it, in its own milliseconds, and the samples a move stands for
            // (`[x, y, t]`, oldest first): the simulator spaces the events as the finger moved,
            // not as they arrived, so a fling keeps its speed.
            "t" to TOUCH_TIME,
            "history" to Arg.Many(Arg.Many(Arg.Num(-8192.0, 1e12), 3), TOUCH_HISTORY),
          ),
        ),
      "tap" to Spec(Tier.VIEWER, mapOf("x" to COORD, "y" to COORD) + SELECTOR + DISPLAY),
      "longPress" to
        Spec(
          Tier.VIEWER,
          mapOf("x" to COORD, "y" to COORD, "durationMs" to DURATION) + SELECTOR + DISPLAY,
        ),
      "swipe" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "x1" to COORD,
            "y1" to COORD,
            "x2" to COORD,
            "y2" to COORD,
            "durationMs" to DURATION,
            "steps" to Arg.Whole(1, 200),
            "holdMs" to DURATION,
          ) + DISPLAY,
        ),
      "scroll" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "x" to COORD,
            "y" to COORD,
            "vscroll" to Arg.Num(-50.0, 50.0),
            "hscroll" to Arg.Num(-50.0, 50.0),
            // 0 from a page streaming a wheel: a settle would hold the next one, and the frames.
            "settleMs" to DURATION,
          ) + DISPLAY,
        ),
      "key" to
        Spec(
          Tier.VIEWER,
          mapOf("key" to Arg.OneOrMany(KEY, 8), "longPress" to Arg.Flag) + DISPLAY,
        ),
      // AI glasses' touchpad, as a person strokes it: the connected glasses' display's. A named
      // stroke, or a touch on the pad itself (in its own coordinates), as `touch` is on a screen.
      "touchpad" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "gesture" to
              Arg.Text(
                16,
                setOf("swipe_forward", "swipe_backward", "swipe_up", "swipe_down", "tap"),
              ),
            "action" to Arg.Text(4, setOf("down", "move", "up")),
            "x" to Arg.Num(0.0, 1541.0),
            "y" to Arg.Num(0.0, 296.0),
          ) + DISPLAY,
        ),
      "back" to Spec(Tier.VIEWER, DISPLAY),
      "home" to Spec(Tier.VIEWER),
      "text" to Spec(Tier.VIEWER, mapOf("text" to Arg.Text(2_000)) + DISPLAY),
      // The person's own camera, which their browser asked them for: its frames, and its end. A
      // scene from a host file (`image`, `video`) is the simulator operator's, not this server's.
      "camera" to
        Spec(
          Tier.VIEWER,
          mapOf("frame" to Arg.Bytes(CAMERA_FRAME_BYTES), "live" to Arg.Flag),
          operatorArgs = mapOf("size" to Arg.Num(0.05, 1.0)),
        ),
      // The person's own microphone, likewise: its samples (16-bit mono PCM) and its end.
      "microphone" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "samples" to Arg.Bytes(MICROPHONE_SAMPLES_BYTES),
            "rate" to Arg.Whole(8_000, 192_000),
            "live" to Arg.Flag,
          ),
          operatorArgs = mapOf("tone" to Arg.Num(0.0, 24_000.0)),
        ),
      "rotary" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "delta" to Arg.Num(-20.0, 20.0),
            "count" to Arg.Whole(1, 40),
            "intervalMs" to Arg.Whole(0, 200),
            "settleMs" to Arg.Whole(0, 1_000),
          ),
          devices = setOf(SimulatorDevice.WATCH),
        ),
      "rotate" to
        Spec(
          Tier.VIEWER,
          mapOf("value" to Arg.Text(9, setOf("0", "90", "180", "270", "portrait", "landscape"))),
          devices = setOf(SimulatorDevice.PHONE),
        ),
      // Display settings, as a person changes them in the device's Settings: only this session's
      // device, and nothing outside it.
      "uimode" to Spec(Tier.VIEWER, mapOf("night" to Arg.Text(4, setOf("yes", "no", "auto")))),
      "fontScale" to Spec(Tier.VIEWER, mapOf("value" to Arg.Num(0.5, 3.0))),
      "display" to
        Spec(
          Tier.VIEWER,
          operatorArgs =
            mapOf(
              // `wm size` / `wm density`: a size in pixels, as the simulator takes it.
              "size" to Arg.Matching(Regex("[0-9]{2,4}x[0-9]{2,4}|reset"), 9),
              "density" to Arg.Either(listOf(Arg.Whole(72, 800), Arg.Text(5, setOf("reset")))),
            ),
        ),
      // A foldable's fold and the reference devices a session can start as: what a person does
      // with the device in their hands, bounded to the sizes the start profiles already offer.
      "posture" to
        Spec(
          Tier.VIEWER,
          mapOf("value" to FOLD.getValue("posture")) + (FOLD - "posture"),
          devices = setOf(SimulatorDevice.PHONE),
        ),
      // A foldable's hinge, turned as a hand turns it, over at most a few seconds.
      "fold" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "value" to
              Arg.Text(
                11,
                setOf(
                  "open",
                  "flat",
                  "unfold",
                  "half",
                  "half-opened",
                  "close",
                  "closed",
                  "shut",
                  "fold",
                ),
              ),
            "angle" to Arg.Num(0.0, 180.0),
            "durationMs" to DURATION,
          ),
          devices = setOf(SimulatorDevice.PHONE),
        ),
      "device" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "value" to
              Arg.Text(15, setOf("phone", "foldable", "foldable-folded", "tablet", "desktop")),
          ),
          devices = setOf(SimulatorDevice.PHONE),
          operatorArgs = mapOf("density" to DENSITY),
        ),
      // Any size: the operator's, since a bigger display costs more to run and stream.
      "resize" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "widthDp" to Arg.Whole(120, 3840),
            "heightDp" to Arg.Whole(120, 3840),
            "density" to DENSITY,
          ) + FOLD,
          devices = setOf(SimulatorDevice.PHONE),
        ),
      "launch" to Spec(Tier.VIEWER),
      // Reading what is on screen: nothing a person cannot already see.
      "info" to Spec(Tier.VIEWER),
      "ping" to Spec(Tier.VIEWER),
      "hierarchy" to Spec(Tier.VIEWER, mapOf("flat" to Arg.Flag)),
      // The Compose tree; counting recompositions only times the app's own composition.
      "composition" to Spec(Tier.VIEWER, mapOf("count" to Arg.Flag)),
      "theme" to Spec(Tier.VIEWER),
      // compose-preview-daemon's data products, by kind (`layout/inspector`), read off the screen.
      "data" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "kind" to Arg.Matching(Regex("[a-z0-9][a-z0-9/._-]*"), 64),
            "record" to Arg.Flag,
            "reset" to Arg.Flag,
          ),
        ),
      "find" to Spec(Tier.VIEWER, SELECTOR),
      "activities" to Spec(Tier.VIEWER),
      "wait" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "ms" to Arg.Whole(0, 3_000),
            "until" to Arg.Text(5, setOf("still")),
            "quietMs" to Arg.Whole(50, 2_000),
          ),
        ),
      "notifications" to Spec(Tier.VIEWER, mapOf("op" to Arg.Text(5, setOf("open", "close")))),
      "drawer" to
        Spec(
          Tier.VIEWER,
          mapOf("action" to Arg.Text(5, setOf("open", "close"))),
          devices = setOf(SimulatorDevice.PHONE),
        ),
      "launcher" to
        Spec(
          Tier.VIEWER,
          mapOf("index" to Arg.Whole(0, 200), "label" to Arg.Text(100)),
          devices = setOf(SimulatorDevice.WATCH),
        ),
      "tiles" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "op" to
              Arg.Text(
                8,
                setOf(
                  "list",
                  "add",
                  "remove",
                  "show",
                  "next",
                  "prev",
                  "refresh",
                  "layout",
                  "renderer",
                ),
              ),
            "index" to Arg.Whole(0, 50),
            "value" to Arg.Text(6, setOf("list", "tiles", "pages", "base", "latest")),
            // The carousel's own: a tile or widget service the installed app declares, which
            // the simulator looks up by class name, never an arbitrary intent.
            "component" to Arg.Matching(COMPONENT, 300),
          ),
          devices = setOf(SimulatorDevice.WATCH),
        ),
      "audio" to
        Spec(
          Tier.VIEWER,
          mapOf("volume" to Arg.Whole(0, 30), "mute" to Arg.Flag),
        ),
      // A plugin's control panel (steps, heart rate, location, …): the values it offers a person to
      // change, each checked again by the simulator against the panel's own ranges.
      "controls" to
        Spec(
          Tier.VIEWER,
          mapOf(
            "op" to Arg.Text(8, setOf("list", "set", "document")),
            "panel" to CONTROL_PANEL,
            "key" to CONTROL_KEY,
            "value" to Arg.Scalar,
            "values" to Arg.MapOf(CONTROL_KEY_PATTERN, Arg.Scalar, 16),
          ),
        ),
      // App and device state: an operator's, or an agent's testing the app.
      "notification" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "key" to Arg.Text(300),
            "op" to
              Arg.Text(
                8,
                setOf("tap", "action", "reply", "dismiss", "snooze", "expand", "collapse"),
              ),
            "index" to Arg.Whole(0, 10),
            "text" to Arg.Text(2_000),
            "ms" to Arg.Whole(0, 86_400_000),
          ),
        ),
      // A sandboxed app's hosts off its allowHosts (SimulatorHostApprovals): the operator's only,
      // since an allowed host is one the server then connects to for the app.
      SimulatorHostApprovals.COMMAND to
        Spec(
          Tier.OPERATOR,
          SimulatorHostApprovals.ARGUMENTS.associateWith {
            Arg.OneOrMany(Arg.Matching(HOST_NAME, 253), 20)
          },
        ),
      "permissions" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "policy" to Arg.Text(5, setOf("grant", "deny", "ask")),
            "grant" to Arg.Many(Arg.Text(200), 50),
            "deny" to Arg.Many(Arg.Text(200), 50),
            "answer" to Arg.Text(5, setOf("grant", "deny")),
            "requestId" to Arg.Whole(0, Long.MAX_VALUE),
            "reset" to Arg.Flag,
          ),
        ),
      "network" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "mode" to Arg.Text(9, (SimulatorAppConfig.NETWORK_MODES + "wear").toSet()),
            "wifi" to Arg.Flag,
            "bluetooth" to Arg.Flag,
            "mobile" to Arg.Text(4, setOf("none", "off", "auto", "on")),
            "wifiWhenCharging" to Arg.Flag,
            "data" to Arg.Flag,
            "airplane" to Arg.Flag,
            "metered" to Arg.Flag,
          ),
        ),
      "startActivity" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "intent" to
              Arg.Obj(
                mapOf(
                  "action" to Arg.Text(200),
                  "data" to Arg.Text(2_000),
                  "component" to Arg.Text(300),
                  "type" to Arg.Text(100),
                  "categories" to Arg.Many(Arg.Text(200), 10),
                ),
              ),
            "forceStop" to Arg.Flag,
            "savedState" to Arg.Text(4 * 1024 * 1024),
          ),
        ),
      "logcat" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "op" to Arg.Text(5, setOf("dump", "clear")),
            "tail" to Arg.Whole(1, 2_000),
            "since" to Arg.Whole(0, Int.MAX_VALUE.toLong()),
            "generation" to Arg.Whole(0, Int.MAX_VALUE.toLong()),
            "default" to Arg.Text(1, setOf("V", "D", "I", "W", "E")),
            "regex" to Arg.Text(200),
          ),
        ),
      "forceStop" to Spec(Tier.OPERATOR),
      "clearData" to Spec(Tier.OPERATOR),
      // The debug tools an APK would otherwise have to bundle: leak analysis (no heap dump path:
      // the dump stays on the server, and is deleted), StrictMode, and the network inspector's
      // exchanges, credential headers redacted, and its logcat writer (no HAR or NetLog paths).
      "leaks" to
        Spec(
          Tier.OPERATOR,
          mapOf("op" to Arg.Text(7, setOf("status", "analyze", "clear")), "wait" to Arg.Flag),
        ),
      "strictMode" to
        Spec(Tier.OPERATOR, mapOf("op" to Arg.Text(6, setOf("list", "clear", "enable")))),
      "http" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "record" to Arg.Flag,
            "clear" to Arg.Flag,
            "limit" to Arg.Whole(1, 1_000),
            "exchange" to Arg.Whole(1, Long.MAX_VALUE),
            "logcat" to Arg.Text(7, setOf("none", "basic", "headers", "body")),
          ),
        ),
      "recreate" to Spec(Tier.OPERATOR),
      "kill" to Spec(Tier.OPERATOR),
      "savedState" to Spec(Tier.OPERATOR),
      "dataLayer" to
        Spec(
          Tier.OPERATOR,
          mapOf("addCapability" to Arg.Text(200), "removeCapability" to Arg.Text(200)),
        ),
      "battery" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "level" to Arg.Whole(0, 100),
            "plugged" to Arg.Text(8, setOf("ac", "usb", "wireless", "none")),
            "charging" to Arg.Flag,
            "powerSave" to Arg.Flag,
          ),
        ),
      "location" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "lat" to Arg.Num(-90.0, 90.0),
            "lng" to Arg.Num(-180.0, 180.0),
            "accuracy" to Arg.Num(0.0, 100_000.0),
            "altitude" to Arg.Num(-1_000.0, 100_000.0),
            "bearing" to Arg.Num(0.0, 360.0),
            "speed" to Arg.Num(0.0, 1_000.0),
            "place" to Arg.Text(120),
            "locality" to Arg.Text(120),
            "adminArea" to Arg.Text(120),
            "country" to Arg.Text(120),
            "countryCode" to Arg.Text(8),
            "postalCode" to Arg.Text(32),
            "address" to Arg.Text(240),
          ),
        ),
      "bluetooth" to Spec(Tier.OPERATOR, BLUETOOTH),
      "genai" to Spec(Tier.OPERATOR, GENAI),
      "timezone" to Spec(Tier.OPERATOR, mapOf("value" to Arg.Text(64))),
      "qualifiers" to Spec(Tier.OPERATOR, mapOf("value" to Arg.Text(64))),
      "clipboard" to Spec(Tier.OPERATOR, mapOf("text" to Arg.Text(10_000), "clear" to Arg.Flag)),
      // The app's own storage: its SharedPreferences, DataStore files and SQLite databases, read
      // and edited where the app reads them. Never a path, a host file or a class to load.
      "prefs" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "op" to Arg.Text(6, setOf("list", "get", "set", "remove", "clear")),
            "store" to
              Arg.Text(
                24,
                setOf(
                  "sharedprefs",
                  "sharedpreferences",
                  "datastore",
                  "preferencesdatastore",
                  "proto",
                  "protodatastore",
                  "mmkv",
                ),
              ),
            "name" to STORE_NAME,
            "key" to Arg.Text(1_000),
            "field" to Arg.Text(1_000),
            // The value's type, `type` to the simulator: a command's `type` is its envelope's.
            "valueType" to
              Arg.Text(
                9,
                setOf("string", "boolean", "bool", "int", "long", "float", "double", "stringset"),
              ),
            "value" to STORE_VALUE,
          ),
          renames = mapOf("valueType" to "type"),
        ),
      "datastore" to Spec(Tier.OPERATOR, mapOf("name" to STORE_NAME)),
      "db" to
        Spec(
          Tier.OPERATOR,
          mapOf(
            "name" to STORE_NAME,
            "sql" to Sql,
            "args" to
              Arg.Many(
                Arg.Either(
                  listOf(
                    Arg.Whole(Long.MIN_VALUE, Long.MAX_VALUE),
                    Arg.Num(-1e300, 1e300),
                    Arg.Text(100_000),
                  ),
                ),
                100,
              ),
            "limit" to Arg.Whole(1, 1_000),
            "write" to Arg.Flag,
          ),
        ),
    )

  private const val NETWORK = "network"

  /**
   * What a viewer may set of a watch's own network ([SimulatorSessions.Session.setsWatchNetwork]):
   * its radios and how it picks between them, or no network. Never the phone's.
   */
  private val WATCH_NETWORK =
    Spec(
      Tier.VIEWER,
      mapOf(
        "mode" to Arg.Text(7, setOf("wear", "offline")),
        "wifi" to Arg.Flag,
        "bluetooth" to Arg.Flag,
        "mobile" to Arg.Text(4, setOf("none", "off", "auto", "on")),
        "wifiWhenCharging" to Arg.Flag,
        "airplane" to Arg.Flag,
        "metered" to Arg.Flag,
      ),
      devices = setOf(SimulatorDevice.WATCH),
    )

  /** The fields of `network`'s state a viewer reads: not the hosts and home network names in it. */
  private val WATCH_NETWORK_STATE = WATCH_NETWORK.args.keys + setOf("default", "internet")

  /** [result], the simulator's answer to [decision], as [tier] may see it. */
  fun result(decision: Decision.Allowed, tier: Tier, result: JsonElement?): JsonElement? =
    if (tier == Tier.VIEWER && decision.cmd == NETWORK && result is JsonObject)
      JsonObject(result.filterKeys { it in WATCH_NETWORK_STATE })
    else result

  /** The largest camera frame a viewer sends: a JPEG of a few hundred kilobytes at most. */
  const val CAMERA_FRAME_BYTES = 1024 * 1024

  /** The most microphone samples a viewer sends at once: about a second at 48 kHz. */
  const val MICROPHONE_SAMPLES_BYTES = 128 * 1024

  /**
   * Command names [tier] may send, for the lane message and the API's discovery; [logs] and
   * [watchNetwork] as [check] takes them.
   */
  fun commands(tier: Tier, logs: Boolean = false, watchNetwork: Boolean = false): List<String> =
    SPECS.filter { (cmd, spec) ->
        allows(tier, spec.tier) || (logs && cmd == LOGCAT) || (watchNetwork && cmd == NETWORK)
      }
      .keys
      .sorted()

  private const val LOGCAT = "logcat"

  private fun allows(caller: Tier, needed: Tier) = caller == Tier.OPERATOR || needed == Tier.VIEWER

  /**
   * Check [message] (`{"cmd":…, "device"?:…, …args}`) for a session running [devices] by a caller
   * of [tier]. Unknown keys are dropped; a known key with a bad value refuses the whole command, so
   * a typo is reported rather than silently sent without it.
   *
   * [logs] lets a viewer read the log ([SimulatorSessions.Session.readsLogs]), not clear it.
   * [watchNetwork] lets one set the watch's network ([WATCH_NETWORK]).
   */
  fun check(
    message: JsonObject,
    devices: List<SimulatorDevice>,
    tier: Tier,
    logs: Boolean = false,
    watchNetwork: Boolean = false,
  ): Decision {
    val cmd =
      (message["cmd"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return Decision.Refused("a command needs a \"cmd\"")
    val spec =
      WATCH_NETWORK.takeIf { cmd == NETWORK && tier == Tier.VIEWER && watchNetwork }
        ?: SPECS[cmd]
        ?: return Decision.Refused("\"$cmd\" is not a command this server offers")
    val readsLog =
      logs &&
        cmd == LOGCAT &&
        (message["op"] as? JsonPrimitive)?.contentOrNull.let { it == null || it == "dump" }
    if (!allows(tier, spec.tier) && !readsLog) {
      return Decision.Refused("\"$cmd\" needs operator access")
    }
    val named = (message["device"] as? JsonPrimitive)?.contentOrNull
    val device =
      if (named == null) devices.first()
      else
        SimulatorDevice.of(named)?.takeIf { it in devices }
          ?: return Decision.Refused(
            "this session has no device \"$named\"; it runs ${devices.map { it.id }}",
          )
    if (spec.devices != null && device !in spec.devices) {
      return Decision.Refused("\"$cmd\" is for ${spec.devices.map { it.id }}, not ${device.id}")
    }
    val out = LinkedHashMap<String, JsonElement>()
    out["cmd"] = JsonPrimitive(cmd)
    for ((key, value) in message) {
      if (key == "cmd" || key == "device" || key == "id" || key == "type") continue
      // An operator's argument from a viewer is dropped, as an unknown one is.
      val arg =
        spec.args[key] ?: spec.operatorArgs[key]?.takeIf { tier == Tier.OPERATOR } ?: continue
      if (value is JsonNull) continue
      val normalised = if (cmd == "key" && key == "key") normaliseKeys(value) else value
      out[spec.renames[key] ?: key] =
        arg.check(normalised) ?: return Decision.Refused("\"$cmd\": bad value for \"$key\"")
    }
    return Decision.Allowed(cmd, device, JsonObject(out))
  }

  private fun normaliseKeys(value: JsonElement): JsonElement {
    fun one(e: JsonElement): JsonElement {
      val s = (e as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return e
      return JsonPrimitive(s.trim().uppercase().removePrefix("KEYCODE_"))
    }
    return if (value is JsonArray) JsonArray(value.map(::one)) else one(value)
  }

  /** Keys whose values name files on this host, wherever they appear in a result or event. */
  private val HOST_PATH_KEYS =
    setOf(
      "path",
      "hostPath",
      "apk",
      "apkPath",
      "classesJar",
      "classes",
      "dataDir",
      "cacheDir",
      "sourceDir",
      "jar",
      "jars",
      "file",
      "files",
      "dir",
      "directory",
      "entry",
      "cache",
      "command",
      "ffmpeg",
      "recording",
    )

  /**
   * [element] without the host's file system in it: keys in [HOST_PATH_KEYS] are removed and any
   * string naming one of [hostRoots] becomes `"…"`. Device paths (`/data/…`, `/sdcard/…`) stay.
   */
  fun redact(element: JsonElement, hostRoots: List<String>): JsonElement =
    when (element) {
      is JsonObject ->
        JsonObject(
          element.filterKeys { it !in HOST_PATH_KEYS }.mapValues { redact(it.value, hostRoots) },
        )
      is JsonArray -> JsonArray(element.map { redact(it, hostRoots) })
      is JsonPrimitive ->
        if (element.isString && hostRoots.any { it.length > 1 && element.content.contains(it) })
          JsonPrimitive("…")
        else element
      JsonNull -> element
    }

  /**
   * Events a viewer is shown, and the fields of each: enough to follow the app (what activity is
   * up, a notification arriving, an intent nothing handles), nothing of the host.
   */
  private val VIEWER_EVENTS: Map<String, Set<String>> =
    mapOf(
      "ready" to emptySet(),
      "activity" to setOf("state", "activity", "display"),
      "notification" to setOf("state", "key", "title", "text", "channel"),
      "error" to setOf("message", "error", "intent"),
      "permissions" to setOf("state", "permission", "permissions", "requestId"),
      "home" to setOf("surface"),
      "surface" to setOf("surface"),
      "tile" to setOf("state", "component"),
      "service" to setOf("state", "service"),
      "datalayer" to setOf("kind", "path", "type"),
      "controls" to setOf("panel"),
      "camera" to setOf("state", "camera", "facing"),
      "microphone" to setOf("state"),
    )

  /** [event] as [tier] may see it, or null when it is not shown. */
  fun event(event: JsonObject, tier: Tier, hostRoots: List<String>): JsonObject? {
    val name = (event["event"] as? JsonPrimitive)?.contentOrNull ?: return null
    if (tier == Tier.OPERATOR) return redact(event, hostRoots) as JsonObject
    val fields = VIEWER_EVENTS[name] ?: return null
    // A Data Layer `path` is the app's message path, not a file: keep it, by name, before
    // redaction drops every `path`.
    val kept = event.filterKeys { it == "event" || it in fields }
    val redacted = redact(JsonObject(kept - "path"), hostRoots) as JsonObject
    val path = kept["path"]?.takeIf { name == "datalayer" }
    return if (path == null) redacted else JsonObject(redacted + ("path" to path))
  }
}
