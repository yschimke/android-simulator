package ee.schimke.composeai.simulator.inspect;

import ee.schimke.composeai.simulator.net.HostClock;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import okhttp3.Headers;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

/**
 * The network inspector's interceptor, last of the app's OkHttp 5 network interceptors while
 * recording. It keeps to a network interceptor's contract: {@code proceed} exactly once with the
 * request it was given, and the response handed back unchanged but for its body, which is a tee of
 * the same bytes.
 *
 * <p>Nothing here may change what the app sees:
 *
 * <ul>
 *   <li>a request body is copied only when it can be written twice (not {@code isOneShot()} or
 *       {@code isDuplex()}) and says how long it is, up to {@link HttpInspector#MAX_BODY};
 *   <li>the response body is never read ahead: bytes are copied as the app reads them, so a stream
 *       (server-sent events, a long poll) flows as it did, and an unread body costs nothing;
 *   <li>any failure of the inspector's own (a {@code LinkageError} against an OkHttp 5 release
 *       without a method used here, say) is recorded and the call goes on uninspected; the call's
 *       own {@code IOException} is recorded and rethrown as it was.
 * </ul>
 *
 * Only loaded once recording first routes a call here, so an app without OkHttp never links against
 * it.
 */
final class OkHttpTap implements Interceptor {

  static final OkHttpTap INSTANCE = new OkHttpTap();

  private OkHttpTap() {}

  @Override
  public Response intercept(Interceptor.Chain chain) throws IOException {
    Request request = chain.request();
    HttpExchange exchange;
    try {
      exchange = sent(request);
    } catch (RuntimeException | LinkageError e) {
      HttpInspector.inspectorFailed(e);
      return chain.proceed(request);
    }
    Response response;
    try {
      response = chain.proceed(request);
    } catch (IOException | RuntimeException e) {
      HttpInspector.finished(exchange, String.valueOf(e));
      throw e;
    }
    try {
      return received(exchange, response);
    } catch (RuntimeException | LinkageError e) {
      HttpInspector.finished(exchange, "inspector: " + e);
      return response;
    }
  }

  private static HttpExchange sent(Request request) {
    RequestBody body = request.body();
    byte[] bytes = null;
    long size = -1;
    String omitted = null;
    String type = null;
    if (body != null) {
      MediaType mediaType = body.contentType();
      type = mediaType == null ? null : mediaType.toString();
      if (body.isOneShot() || body.isDuplex()) {
        omitted = body.isDuplex() ? "duplex" : "one-shot";
      } else {
        try {
          size = body.contentLength();
          if (size < 0) {
            omitted = "unknown length";
          } else if (size > HttpInspector.MAX_BODY) {
            omitted = "over " + HttpInspector.MAX_BODY + " bytes";
          } else {
            Buffer copy = new Buffer();
            body.writeTo(copy);
            bytes = copy.readByteArray();
          }
        } catch (IOException e) {
          omitted = "unreadable: " + e;
        }
      }
    }
    return HttpInspector.started(
        request.method(),
        request.url().toString(),
        headers(request.headers()),
        type,
        bytes,
        size,
        omitted);
  }

  private static Response received(HttpExchange exchange, Response response) {
    ResponseBody body = response.body();
    MediaType mediaType = body.contentType();
    exchange.responded(
        HostClock.nanos(),
        response.protocol().toString(),
        response.code(),
        response.message(),
        headers(response.headers()),
        mediaType == null ? null : mediaType.toString());
    if (body.contentLength() == 0) {
      HttpInspector.finished(exchange, null);
      return response;
    }
    return response.newBuilder().body(new Tee(body, exchange)).build();
  }

  private static List<HttpExchange.Header> headers(Headers headers) {
    List<HttpExchange.Header> list = new ArrayList<>(headers.size());
    for (int i = 0; i < headers.size(); i++) {
      list.add(new HttpExchange.Header(headers.name(i), headers.value(i)));
    }
    return list;
  }

  /** The response body, copying what the app reads into the exchange. */
  private static final class Tee extends ResponseBody {
    private final ResponseBody delegate;
    private final BufferedSource source;

    Tee(ResponseBody delegate, HttpExchange exchange) {
      this.delegate = delegate;
      this.source = Okio.buffer(new TeeSource(delegate.source(), exchange));
    }

    @Override
    public MediaType contentType() {
      return delegate.contentType();
    }

    @Override
    public long contentLength() {
      return delegate.contentLength();
    }

    @Override
    public BufferedSource source() {
      return source;
    }
  }

  private static final class TeeSource extends ForwardingSource {
    private final HttpExchange exchange;

    TeeSource(okio.Source delegate, HttpExchange exchange) {
      super(delegate);
      this.exchange = exchange;
    }

    @Override
    public long read(Buffer sink, long byteCount) throws IOException {
      long read;
      try {
        read = super.read(sink, byteCount);
      } catch (IOException | RuntimeException e) {
        HttpInspector.finished(exchange, String.valueOf(e));
        throw e;
      }
      if (read == -1) {
        HttpInspector.finished(exchange, null);
        return read;
      }
      try {
        int kept = (int) Math.min(read, exchange.room());
        byte[] copy = new byte[kept];
        if (kept > 0) {
          // The bytes just read are the last [read] of the sink.
          Buffer view = new Buffer();
          sink.copyTo(view, sink.size() - read, kept);
          view.readFully(copy);
        }
        exchange.received(copy, 0, kept, read);
      } catch (RuntimeException | LinkageError e) {
        HttpInspector.inspectorFailed(e);
      }
      return read;
    }

    @Override
    public void close() throws IOException {
      try {
        super.close();
      } finally {
        HttpInspector.finished(exchange, null);
      }
    }
  }
}
