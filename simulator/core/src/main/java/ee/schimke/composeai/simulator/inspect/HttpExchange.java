package ee.schimke.composeai.simulator.inspect;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One request and its response as the network inspector saw them on the wire (OkHttp's network
 * interceptors): after the app's own interceptors and OkHttp's bridge, so with the headers sent and
 * a body as encoded (gzip included). A redirect or retry is an exchange of its own.
 *
 * <p>Filled from OkHttp's threads and read from the control channel's and the window's, so every
 * mutable field is read and written under the exchange's lock.
 */
public final class HttpExchange {

  /** Where an exchange is. */
  public enum State {
    /** Sent; no response headers yet. */
    SENT,
    /** Response headers in; the body is still being read by the app. */
    RECEIVING,
    /** The body was read to its end or closed. */
    COMPLETE,
    /** The call failed: {@link #error}. */
    FAILED
  }

  /** A header line, as sent or received. */
  public record Header(String name, String value) {}

  public final long id;
  public final long startedMillis;
  final long startedNanos;
  public final String method;
  public final String url;
  public final List<Header> requestHeaders;
  public final String requestContentType;

  /** Up to {@link HttpInspector#MAX_BODY} bytes, or null with {@link #requestBodyOmitted}. */
  public final byte[] requestBody;

  /** The request body's length, -1 unknown. */
  public final long requestBodySize;

  /** Why the request body was not kept (one-shot, duplex, too big), or null. */
  public final String requestBodyOmitted;

  /** Calling stack trace when privacy auditing is active; null otherwise. */
  public final StackTraceElement[] callerStack;

  private State state = State.SENT;
  private String protocol;
  private int code;
  private String message;
  private List<Header> responseHeaders = Collections.emptyList();
  private String responseContentType;
  private final ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
  private long responseBytes;
  private boolean responseTruncated;
  private long headersNanos = -1;
  private long endNanos = -1;
  private String error;

  HttpExchange(
      long id,
      long startedMillis,
      long startedNanos,
      String method,
      String url,
      List<Header> requestHeaders,
      String requestContentType,
      byte[] requestBody,
      long requestBodySize,
      String requestBodyOmitted,
      StackTraceElement[] callerStack) {
    this.id = id;
    this.startedMillis = startedMillis;
    this.startedNanos = startedNanos;
    this.method = method;
    this.url = url;
    this.requestHeaders = List.copyOf(requestHeaders);
    this.requestContentType = requestContentType;
    this.requestBody = requestBody;
    this.requestBodySize = requestBodySize;
    this.requestBodyOmitted = requestBodyOmitted;
    this.callerStack = callerStack;
  }

  synchronized void responded(
      long nanos, String protocol, int code, String message, List<Header> headers, String type) {
    this.headersNanos = nanos;
    this.protocol = protocol;
    this.code = code;
    this.message = message;
    this.responseHeaders = new ArrayList<>(headers);
    this.responseContentType = type;
    this.state = State.RECEIVING;
  }

  /** [count] more body bytes arrived; the first [kept] of them are in [bytes] at [offset]. */
  synchronized void received(byte[] bytes, int offset, int kept, long count) {
    responseBody.write(bytes, offset, kept);
    responseBytes += count;
    if (kept < count) responseTruncated = true;
  }

  /** Room left for body bytes. */
  synchronized int room() {
    return Math.max(0, HttpInspector.MAX_BODY - responseBody.size());
  }

  /** Ends the exchange once: true the first time. */
  synchronized boolean finish(long nanos, String failure) {
    if (state == State.COMPLETE || state == State.FAILED) return false;
    endNanos = nanos;
    if (failure != null) {
      error = failure;
      state = State.FAILED;
    } else {
      state = State.COMPLETE;
    }
    return true;
  }

  public synchronized State state() {
    return state;
  }

  public synchronized String protocol() {
    return protocol;
  }

  public synchronized int code() {
    return code;
  }

  public synchronized String message() {
    return message;
  }

  public synchronized List<Header> responseHeaders() {
    return List.copyOf(responseHeaders);
  }

  public synchronized String responseContentType() {
    return responseContentType;
  }

  /** The body bytes kept, as received (still gzip when the server sent it so). */
  public synchronized byte[] responseBody() {
    return responseBody.toByteArray();
  }

  /** Every body byte the app read, kept or not. */
  public synchronized long responseBytes() {
    return responseBytes;
  }

  public synchronized boolean responseTruncated() {
    return responseTruncated;
  }

  /** Milliseconds from sending to the response headers, -1 before them. */
  public synchronized double waitMs() {
    return headersNanos < 0 ? -1 : (headersNanos - startedNanos) / 1e6;
  }

  /** Milliseconds from sending to the end, -1 while open. */
  public synchronized double totalMs() {
    return endNanos < 0 ? -1 : (endNanos - startedNanos) / 1e6;
  }

  public synchronized String error() {
    return error;
  }

  /** The first value of response header [name], ignoring case; or null. */
  public synchronized String responseHeader(String name) {
    for (Header h : responseHeaders) {
      if (h.name().equalsIgnoreCase(name)) return h.value();
    }
    return null;
  }
}
