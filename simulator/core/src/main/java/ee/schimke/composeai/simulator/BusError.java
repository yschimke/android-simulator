package ee.schimke.composeai.simulator;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A request on the device bus or the Data Layer that failed, as its reply's {@code error} says:
 * {@code {"code", "message", "class"?}}. The code is a binder exception code ({@code EX_*}, what
 * {@code Parcel.writeException} writes) for what the answering side refused or threw, or a binder
 * status ({@link #UNKNOWN_TRANSACTION}, {@link #DEAD_OBJECT}, {@link #TIMED_OUT}) for what the bus
 * could not do; {@code class} names an exception no code stands for. The world's {@code BusError}
 * is the same on the wire.
 *
 * <p>An op throws one (or any exception, {@link #of}) to answer with it; a request's future fails
 * with one.
 */
public final class BusError extends RuntimeException {
  public static final int EX_SECURITY = -1;
  public static final int EX_ILLEGAL_ARGUMENT = -3;
  public static final int EX_NULL_POINTER = -4;
  public static final int EX_ILLEGAL_STATE = -5;
  public static final int EX_UNSUPPORTED_OPERATION = -7;

  /** No such op, as a binder answers a transaction code it does not know. */
  public static final int UNKNOWN_TRANSACTION = -74;

  /** The node asked left, or is not on the bus. */
  public static final int DEAD_OBJECT = -32;

  /** The node asked did not answer in time. */
  public static final int TIMED_OUT = -110;

  /** An exception no binder exception code stands for: {@link #className} names it. */
  public static final int UNKNOWN_ERROR = Integer.MIN_VALUE;

  public final int code;

  /** The exception the answering side threw, when no code stands for it; else null. */
  public final String className;

  public BusError(int code, String message) {
    this(code, message, null);
  }

  public BusError(int code, String message, String className) {
    super(message);
    this.code = code;
    this.className = className;
  }

  /** A request's arguments are missing or wrong. */
  public static BusError badRequest(String message) {
    return new BusError(EX_ILLEGAL_ARGUMENT, message);
  }

  /** The caller may not do this: another app's, not its own. */
  public static BusError denied(String message) {
    return new BusError(EX_SECURITY, message);
  }

  /** What the request names is not there, or not in a state to do it. */
  public static BusError illegalState(String message) {
    return new BusError(EX_ILLEGAL_STATE, message);
  }

  /** The node answers no such op. */
  public static BusError noOp(String message) {
    return new BusError(UNKNOWN_TRANSACTION, message);
  }

  /** The node asked is gone. */
  public static BusError gone(String message) {
    return new BusError(DEAD_OBJECT, message);
  }

  /** The node asked did not answer in time. */
  public static BusError timedOut(String message) {
    return new BusError(TIMED_OUT, message);
  }

  /** The reply's {@code error}. */
  public JSONObject toJson() {
    Protocol.Json json = new Protocol.Json().put("code", code).put("message", messageOrEmpty());
    if (className != null) json.put("class", className);
    return json.object();
  }

  /** [error], a reply's {@code error}. */
  public static BusError fromJson(JSONObject error) {
    return new BusError(
        error.optInt("code", UNKNOWN_ERROR),
        error.optString("message", ""),
        error.isNull("class") ? null : error.optString("class", null));
  }

  /**
   * [e] as the error a reply carries: itself when it is one, the failure a future wrapped, else the
   * binder exception code {@code Parcel.writeException} gives it, with its class when none does.
   */
  public static BusError of(Throwable e) {
    Throwable cause =
        (e instanceof ExecutionException || e instanceof CompletionException) && e.getCause() != null
            ? e.getCause()
            : e;
    String message = cause.getMessage() == null ? "" : cause.getMessage();
    if (cause instanceof BusError) return (BusError) cause;
    if (cause instanceof SecurityException) return new BusError(EX_SECURITY, message);
    if (cause instanceof IllegalArgumentException) return new BusError(EX_ILLEGAL_ARGUMENT, message);
    if (cause instanceof NullPointerException) return new BusError(EX_NULL_POINTER, message);
    if (cause instanceof IllegalStateException) return new BusError(EX_ILLEGAL_STATE, message);
    if (cause instanceof UnsupportedOperationException) {
      return new BusError(EX_UNSUPPORTED_OPERATION, message);
    }
    if (cause instanceof JSONException) return new BusError(EX_ILLEGAL_ARGUMENT, message);
    return new BusError(
        UNKNOWN_ERROR,
        cause.getMessage() == null ? cause.toString() : cause.getMessage(),
        cause.getClass().getName());
  }

  private String messageOrEmpty() {
    return getMessage() == null ? "" : getMessage();
  }

  @Override
  public String toString() {
    return "BusError(" + code + (className == null ? "" : ", " + className) + "): " + getMessage();
  }
}
