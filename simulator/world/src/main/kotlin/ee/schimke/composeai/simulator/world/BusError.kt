package ee.schimke.composeai.simulator.world

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * A request that failed, as its reply's `error` says on the device bus and the Data Layer: [code]
 * is a binder exception code (`EX_*`, what `Parcel.writeException` writes) for what the answering
 * side refused or threw, or a binder status (`UNKNOWN_TRANSACTION`, `DEAD_OBJECT`, `TIMED_OUT`) for
 * what the bus itself could not do. [className] names the exception the answering side threw, when
 * it threw one that no code stands for.
 *
 * An op throws one to answer with it; a request that gets one fails with it.
 */
public class BusError(
  public val code: Int,
  message: String,
  public val className: String? = null,
) : RuntimeException(message) {

  /** The reply's `error`: `{"code", "message", "class"?}`. */
  public fun toJson(): JsonObject = buildJsonObject {
    put("code", code)
    put("message", message.orEmpty())
    className?.let { put("class", it) }
  }

  override fun toString(): String =
    "BusError($code${className?.let { ", $it" }.orEmpty()}): $message"

  public companion object {
    public const val EX_SECURITY: Int = -1
    public const val EX_ILLEGAL_ARGUMENT: Int = -3
    public const val EX_NULL_POINTER: Int = -4
    public const val EX_ILLEGAL_STATE: Int = -5
    public const val EX_UNSUPPORTED_OPERATION: Int = -7

    /** No such op, as a binder answers a transaction code it does not know. */
    public const val UNKNOWN_TRANSACTION: Int = -74

    /** The node asked left, or is not on the bus. */
    public const val DEAD_OBJECT: Int = -32

    /** The node asked did not answer in time. */
    public const val TIMED_OUT: Int = -110

    /** An exception no binder exception code stands for: [className] names it. */
    public const val UNKNOWN_ERROR: Int = Int.MIN_VALUE

    /** A request's arguments are missing or wrong. */
    public fun badRequest(message: String): BusError = BusError(EX_ILLEGAL_ARGUMENT, message)

    /** The caller may not do this: another app's, not its own. */
    public fun denied(message: String): BusError = BusError(EX_SECURITY, message)

    /** What the request names is not there, or not in a state to do it. */
    public fun illegalState(message: String): BusError = BusError(EX_ILLEGAL_STATE, message)

    /** The node answers no such op. */
    public fun noOp(message: String): BusError = BusError(UNKNOWN_TRANSACTION, message)

    /** The node asked is gone. */
    public fun gone(message: String): BusError = BusError(DEAD_OBJECT, message)

    /** The node asked did not answer in time. */
    public fun timedOut(message: String): BusError = BusError(TIMED_OUT, message)

    /** [error], a reply's `error`. */
    public fun fromJson(error: JsonObject): BusError =
      BusError(
        (error["code"] as? JsonPrimitive)?.intOrNull ?: UNKNOWN_ERROR,
        (error["message"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        (error["class"] as? JsonPrimitive)?.contentOrNull,
      )

    /**
     * [e] as the error a reply carries: itself when it is one, the failure a future wrapped, else
     * the binder exception code `Parcel.writeException` gives it, with its class when none does.
     */
    public fun of(e: Throwable): BusError {
      val cause =
        if (
          e is java.util.concurrent.ExecutionException ||
            e is java.util.concurrent.CompletionException
        ) {
          e.cause ?: e
        } else {
          e
        }
      return when (cause) {
        is BusError -> cause
        is SecurityException -> BusError(EX_SECURITY, cause.message.orEmpty())
        is IllegalArgumentException -> BusError(EX_ILLEGAL_ARGUMENT, cause.message.orEmpty())
        is NullPointerException -> BusError(EX_NULL_POINTER, cause.message.orEmpty())
        is IllegalStateException -> BusError(EX_ILLEGAL_STATE, cause.message.orEmpty())
        is UnsupportedOperationException ->
          BusError(EX_UNSUPPORTED_OPERATION, cause.message.orEmpty())
        else -> BusError(UNKNOWN_ERROR, cause.message ?: cause.toString(), cause.javaClass.name)
      }
    }
  }
}
