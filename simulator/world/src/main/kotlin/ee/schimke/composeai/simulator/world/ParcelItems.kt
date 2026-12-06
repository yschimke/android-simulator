package ee.schimke.composeai.simulator.world

import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * One value of a parcel as `binder-wire/1` carries it. A parcel is the list of the values written
 * into it, in order, each with its type: what the writer called (`writeInt`, `writeString`,
 * `writeStrongBinder`), not the bytes a device's `libbinder` would lay out. A reader reads them
 * back in the same order, as an AIDL stub reads a device's parcel. Each item is a JSON array, its
 * tag first:
 *
 * |Item    |JSON                                           |Written by                                                   |
 * |--------|-----------------------------------------------|-------------------------------------------------------------|
 * |[I32]   |`["i", 7]`                                     |`writeInt`, `writeBoolean`, a length or a null marker        |
 * |[I64]   |`["l", 7]`                                     |`writeLong`                                                  |
 * |[F32]   |`["f", 0.5]`                                   |`writeFloat`; `"NaN"`, `"Infinity"`, `"-Infinity"` as strings|
 * |[F64]   |`["d", 0.5]`                                   |`writeDouble`, the same                                      |
 * |[Str]   |`["s", "x"]`, `["s", null]`                    |`writeString`                                                |
 * |[Bytes] |`["b", "<base64>"]`                            |the bytes of `writeByteArray`, after its length's `i`        |
 * |[Binder]|`["o", {"owner", "life", "id"}]`, `["o", null]`|`writeStrongBinder`                                          |
 * |[Zeros] |`["z", 8]`                                     |bytes never written (a gap), read as zeros                   |
 */
public sealed interface ParcelItem {
  public data class I32(val value: Int) : ParcelItem

  public data class I64(val value: Long) : ParcelItem

  public data class F32(val value: Float) : ParcelItem

  public data class F64(val value: Double) : ParcelItem

  public data class Str(val value: String?) : ParcelItem

  public class Bytes(public val value: ByteArray) : ParcelItem {
    override fun equals(other: Any?): Boolean = other is Bytes && other.value.contentEquals(value)

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = "Bytes(${value.size})"
  }

  public data class Binder(val ref: BinderRef?) : ParcelItem

  public data class Zeros(val bytes: Int) : ParcelItem
}

/**
 * A binder object on the bus: the node that holds the object ([owner], an app's address or the
 * world's), that node's [life] (a node restarted under the same address is a new life, and its old
 * objects are dead), and the object's [id] there.
 */
public data class BinderRef(val owner: String, val life: String, val id: Long) {
  public fun toJson(): JsonObject = buildJsonObject {
    put("owner", owner)
    put("life", life)
    put("id", id)
  }

  public companion object {
    public fun fromJson(json: JsonObject): BinderRef =
      BinderRef(
        json.getValue("owner").jsonPrimitive.content,
        json.getValue("life").jsonPrimitive.content,
        json.getValue("id").jsonPrimitive.long,
      )
  }
}

/** [ParcelItem]s to and from their JSON. */
public object ParcelItems {

  public fun toJson(items: List<ParcelItem>): JsonArray = buildJsonArray {
    for (item in items) add(toJson(item))
  }

  public fun toJson(item: ParcelItem): JsonArray = buildJsonArray {
    when (item) {
      is ParcelItem.I32 -> {
        add(JsonPrimitive("i"))
        add(JsonPrimitive(item.value))
      }
      is ParcelItem.I64 -> {
        add(JsonPrimitive("l"))
        add(JsonPrimitive(item.value))
      }
      is ParcelItem.F32 -> {
        add(JsonPrimitive("f"))
        add(number(item.value.toDouble()))
      }
      is ParcelItem.F64 -> {
        add(JsonPrimitive("d"))
        add(number(item.value))
      }
      is ParcelItem.Str -> {
        add(JsonPrimitive("s"))
        add(JsonPrimitive(item.value))
      }
      is ParcelItem.Bytes -> {
        add(JsonPrimitive("b"))
        add(JsonPrimitive(Base64.getEncoder().encodeToString(item.value)))
      }
      is ParcelItem.Binder -> {
        add(JsonPrimitive("o"))
        add(item.ref?.toJson() ?: JsonNull)
      }
      is ParcelItem.Zeros -> {
        add(JsonPrimitive("z"))
        add(JsonPrimitive(item.bytes))
      }
    }
  }

  public fun fromJson(json: JsonArray): List<ParcelItem> = json.map { item(it.jsonArray) }

  private fun item(json: JsonArray): ParcelItem {
    val tag = json[0].jsonPrimitive.content
    val value = json.getOrElse(1) { JsonNull }
    return when (tag) {
      "i" -> ParcelItem.I32(value.jsonPrimitive.int)
      "l" -> ParcelItem.I64(value.jsonPrimitive.long)
      "f" -> ParcelItem.F32(number(value).toFloat())
      "d" -> ParcelItem.F64(number(value))
      "s" -> ParcelItem.Str((value as? JsonPrimitive)?.contentOrNull)
      "b" -> ParcelItem.Bytes(Base64.getDecoder().decode(value.jsonPrimitive.content))
      "o" -> ParcelItem.Binder((value as? JsonObject)?.let(BinderRef::fromJson))
      "z" -> ParcelItem.Zeros(value.jsonPrimitive.int)
      else -> throw IllegalArgumentException("unknown parcel item $tag")
    }
  }

  /** JSON has no NaN or infinities: they cross as strings. */
  private fun number(value: Double): JsonPrimitive =
    if (value.isFinite()) JsonPrimitive(value) else JsonPrimitive(value.toString())

  private fun number(json: JsonElement): Double {
    val primitive = json.jsonPrimitive
    return if (primitive.isString) primitive.content.toDouble() else primitive.double
  }
}

/** Reads a parcel's [items] in order, as an AIDL stub or proxy reads a device's parcel. */
public class ParcelReader(private val items: List<ParcelItem>) {
  private var position = 0

  public val remaining: Int
    get() = items.size - position

  private inline fun <reified T : ParcelItem> next(what: String): T {
    val item =
      items.getOrNull(position)
        ?: throw IllegalStateException("read $what past the parcel's end ($position items)")
    position++
    return item as? T
      ?: throw IllegalStateException("read $what at item ${position - 1}, found $item")
  }

  public fun readInt(): Int = next<ParcelItem.I32>("an int").value

  public fun readBoolean(): Boolean = readInt() != 0

  public fun readLong(): Long = next<ParcelItem.I64>("a long").value

  public fun readFloat(): Float = next<ParcelItem.F32>("a float").value

  public fun readDouble(): Double = next<ParcelItem.F64>("a double").value

  public fun readString(): String? = next<ParcelItem.Str>("a string").value

  public fun readStrongBinder(): BinderRef? = next<ParcelItem.Binder>("a binder").ref

  /** `createByteArray`: its length (-1 for null), then its bytes. */
  public fun readByteArray(): ByteArray? {
    val length = readInt()
    if (length < 0) return null
    if (length == 0) return ByteArray(0)
    return next<ParcelItem.Bytes>("a byte array").value
  }

  /**
   * `enforceInterface`: the interface token a proxy writes first, ending in the interface's
   * descriptor. The ints before it (the strict-mode policy and, on a device, the work source and
   * header) are skipped, whichever writer made them.
   */
  public fun enforceInterface(descriptor: String) {
    while (items.getOrNull(position) is ParcelItem.I32) position++
    val token = readString()
    if (token != descriptor) {
      throw SecurityException(
        "Binder invocation to an incorrect interface: $token, not $descriptor",
      )
    }
  }
}

/** Writes a parcel's items in order: what a world service answers with. */
public class ParcelWriter {
  private val written = ArrayList<ParcelItem>()

  public val items: List<ParcelItem>
    get() = written

  public fun write(item: ParcelItem): ParcelWriter = apply { written += item }

  public fun writeInt(value: Int): ParcelWriter = write(ParcelItem.I32(value))

  public fun writeBoolean(value: Boolean): ParcelWriter = writeInt(if (value) 1 else 0)

  public fun writeLong(value: Long): ParcelWriter = write(ParcelItem.I64(value))

  public fun writeFloat(value: Float): ParcelWriter = write(ParcelItem.F32(value))

  public fun writeDouble(value: Double): ParcelWriter = write(ParcelItem.F64(value))

  public fun writeString(value: String?): ParcelWriter = write(ParcelItem.Str(value))

  public fun writeStrongBinder(value: BinderRef?): ParcelWriter = write(ParcelItem.Binder(value))

  public fun writeByteArray(value: ByteArray?): ParcelWriter = apply {
    if (value == null) {
      writeInt(-1)
    } else {
      writeInt(value.size)
      if (value.isNotEmpty()) write(ParcelItem.Bytes(value))
    }
  }

  /** `writeInterfaceToken`: the strict-mode policy (none), then the descriptor. */
  public fun writeInterfaceToken(descriptor: String): ParcelWriter =
    writeInt(0).writeString(descriptor)

  /** `writeNoException`: the reply of a call that returned. */
  public fun writeNoException(): ParcelWriter = writeInt(0)

  /**
   * `writeException`: the reply of a call that threw. [code] is one of the `EX_` codes, which the
   * caller's `readException` turns back into the exception; no remote stack trace follows.
   */
  public fun writeException(code: Int, message: String?): ParcelWriter =
    writeInt(code).writeString(message).writeInt(0)

  /** `writeTypedArray` of an empty array: its length, 0. */
  public fun writeEmptyTypedArray(): ParcelWriter = writeInt(0)

  public fun clear() {
    written.clear()
  }

  public companion object {
    public const val EX_SECURITY: Int = -1
    public const val EX_BAD_PARCELABLE: Int = -2
    public const val EX_ILLEGAL_ARGUMENT: Int = -3
    public const val EX_NULL_POINTER: Int = -4
    public const val EX_ILLEGAL_STATE: Int = -5
    public const val EX_UNSUPPORTED_OPERATION: Int = -7

    /** The `EX_` code an exception a service threw crosses as. */
    public fun codeOf(e: Throwable): Int =
      when (e) {
        is SecurityException -> EX_SECURITY
        is IllegalArgumentException -> EX_ILLEGAL_ARGUMENT
        is NullPointerException -> EX_NULL_POINTER
        is UnsupportedOperationException -> EX_UNSUPPORTED_OPERATION
        else -> EX_ILLEGAL_STATE
      }
  }
}
