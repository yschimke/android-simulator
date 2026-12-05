package ee.schimke.composeai.simulator.inspect;

import ee.schimke.composeai.simulator.net.HostClock;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLHandshakeException;
import okhttp3.Headers;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

/**
 * The simulator's OkHttp 5 application interceptor for HAR replay and per-route fault injection.
 *
 * <p>Appended after the app's own application interceptors (and before OkHttp's {@code
 * ConnectInterceptor}) only while {@link HttpReplay#active()} is true, so replayed and
 * fault-injected calls never open a socket and work with {@code --network offline}. Only loaded
 * once replay or a route rule first routes a call here, so an app without OkHttp never links
 * against it.
 */
final class OkHttpReplay implements Interceptor {

  static final OkHttpReplay INSTANCE = new OkHttpReplay();

  private OkHttpReplay() {}

  @Override
  public Response intercept(Interceptor.Chain chain) throws IOException {
    Request request = chain.request();
    List<HttpExchange.Header> reqHeaders = headers(request.headers());
    CapturedBody captured = captureBody(request.body());

    HttpReplay.Decision decision;
    try {
      decision =
          HttpReplay.decide(
              request.method(),
              request.url().toString(),
              request.url().host(),
              request.url().encodedPath(),
              reqHeaders,
              captured.bytes);
    } catch (RuntimeException | LinkageError e) {
      HttpInspector.inspectorFailed(e);
      return chain.proceed(request);
    }

    if (decision instanceof HttpReplay.Decision.Pass) {
      return chain.proceed(request);
    }

    if (decision instanceof HttpReplay.Decision.Miss miss) {
      if (!miss.fail()) {
        return chain.proceed(request);
      }
      IOException ex = new IOException(miss.message());
      if (HttpInspector.recording()) {
        HttpExchange exchange =
            HttpInspector.started(
                request.method(),
                request.url().toString(),
                reqHeaders,
                captured.type,
                captured.bytes,
                captured.size,
                captured.omitted);
        HttpInspector.finished(exchange, String.valueOf(ex));
      }
      throw ex;
    }

    if (decision instanceof HttpReplay.Decision.Fail fail) {
      HttpExchange exchange =
          HttpInspector.recording()
              ? HttpInspector.started(
                  request.method(),
                  request.url().toString(),
                  reqHeaders,
                  captured.type,
                  captured.bytes,
                  captured.size,
                  captured.omitted)
              : null;
      sleepDelay(fail.delayMs());
      IOException ex = buildException(fail.kind(), fail.message(), request.url().host());
      if (exchange != null) {
        HttpInspector.finished(exchange, String.valueOf(ex));
      }
      throw ex;
    }

    HttpReplay.Decision.Respond respond = (HttpReplay.Decision.Respond) decision;
    HttpExchange exchange =
        HttpInspector.recording()
            ? HttpInspector.started(
                request.method(),
                request.url().toString(),
                reqHeaders,
                captured.type,
                captured.bytes,
                captured.size,
                captured.omitted)
            : null;
    sleepDelay(respond.delayMs());

    MediaType mediaType = respond.contentType() == null ? null : MediaType.parse(respond.contentType());
    byte[] bodyBytes = respond.body() == null ? new byte[0] : respond.body();
    ResponseBody responseBody = ResponseBody.create(bodyBytes, mediaType);

    Headers.Builder hb = new Headers.Builder();
    boolean hasContentType = false;
    for (HttpExchange.Header h : respond.headers()) {
      if (h.name().equalsIgnoreCase("Content-Length")) continue;
      if (h.name().equalsIgnoreCase("Content-Type")) hasContentType = true;
      hb.addUnsafeNonAscii(h.name(), h.value());
    }
    if (!hasContentType && respond.contentType() != null) {
      hb.addUnsafeNonAscii("Content-Type", respond.contentType());
    }
    hb.set("Content-Length", Integer.toString(bodyBytes.length));
    Headers respHeaders = hb.build();

    Protocol proto = toProtocol(respond.protocol());
    Response response =
        new Response.Builder()
            .request(request)
            .protocol(proto)
            .code(respond.status())
            .message(respond.statusText() == null ? "" : respond.statusText())
            .headers(respHeaders)
            .body(responseBody)
            .sentRequestAtMillis(HostClock.millis())
            .receivedResponseAtMillis(HostClock.millis())
            .build();

    if (exchange != null) {
      exchange.responded(
          HostClock.nanos(),
          proto.toString(),
          response.code(),
          response.message(),
          headers(respHeaders),
          mediaType == null ? null : mediaType.toString());
      if (bodyBytes.length > 0) {
        int kept = Math.min(bodyBytes.length, exchange.room());
        exchange.received(bodyBytes, 0, kept, bodyBytes.length);
      }
      HttpInspector.finished(exchange, null);
    }
    return response;
  }

  private static void sleepDelay(long delayMs) throws IOException {
    if (delayMs <= 0) return;
    try {
      Thread.sleep(delayMs);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("interrupted during injected network delay");
    }
  }

  private static IOException buildException(
      HttpReplay.FaultKind kind, String message, String host) {
    switch (kind) {
      case CONNECTION_RESET:
        return new SocketException(message);
      case TIMEOUT:
        return new SocketTimeoutException(message);
      case DNS_ERROR:
        return new UnknownHostException(host != null ? host + ": " + message : message);
      case EOF:
        return new EOFException(message);
      case TLS_ERROR:
        return new SSLHandshakeException(message);
      case IO_ERROR:
      default:
        return new IOException(message);
    }
  }

  private static Protocol toProtocol(String protocol) {
    if ("h2".equalsIgnoreCase(protocol)) return Protocol.HTTP_2;
    if ("http/1.0".equalsIgnoreCase(protocol)) return Protocol.HTTP_1_0;
    return Protocol.HTTP_1_1;
  }

  private static List<HttpExchange.Header> headers(Headers headers) {
    List<HttpExchange.Header> list = new ArrayList<>(headers.size());
    for (int i = 0; i < headers.size(); i++) {
      list.add(new HttpExchange.Header(headers.name(i), headers.value(i)));
    }
    return list;
  }

  private record CapturedBody(byte[] bytes, long size, String type, String omitted) {}

  private static CapturedBody captureBody(RequestBody body) {
    if (body == null) return new CapturedBody(null, -1, null, null);
    MediaType mediaType = body.contentType();
    String type = mediaType == null ? null : mediaType.toString();
    if (body.isOneShot() || body.isDuplex()) {
      return new CapturedBody(null, -1, type, body.isDuplex() ? "duplex" : "one-shot");
    }
    try {
      long size = body.contentLength();
      if (size < 0) return new CapturedBody(null, size, type, "unknown length");
      if (size > HttpInspector.MAX_BODY) {
        return new CapturedBody(null, size, type, "over " + HttpInspector.MAX_BODY + " bytes");
      }
      Buffer copy = new Buffer();
      body.writeTo(copy);
      return new CapturedBody(copy.readByteArray(), size, type, null);
    } catch (IOException e) {
      return new CapturedBody(null, -1, type, "unreadable: " + e);
    }
  }
}
