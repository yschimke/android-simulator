package ee.schimke.composeai.simulator.inspect;

import java.io.IOException;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.ForwardingSource;
import okio.Source;

/**
 * Tells {@link RefusedSignIn} of each request that carried a token of the simulator's and was
 * refused: the last network interceptor of every call. Any other call costs one header lookup, and
 * no call's request or response is changed.
 *
 * <p>The refusal's body is never read ahead: it is copied as the app reads it, and the refusal is
 * told once the app has read it or closed it, so nothing waits for a server that is still sending.
 */
final class OkHttpSignInWatch implements Interceptor {

  static final OkHttpSignInWatch INSTANCE = new OkHttpSignInWatch();

  /** A longer body is not quoted. */
  private static final int MAX_BODY = 64 << 10;

  private OkHttpSignInWatch() {}

  @Override
  public Response intercept(Interceptor.Chain chain) throws IOException {
    Request request = chain.request();
    Response response = chain.proceed(request);
    try {
      if (!RefusedSignIn.refuses(response.code())
          || !RefusedSignIn.simulated(request.header("Authorization"))) {
        return response;
      }
      ResponseBody body = response.body();
      Refusal refusal = new Refusal(body.source(), request, response);
      if (body.contentLength() == 0) {
        refusal.tell();
        return response;
      }
      return response.newBuilder().body(new OkHttpTap.Tee(body, refusal)).build();
    } catch (RuntimeException | LinkageError e) {
      HttpInspector.inspectorFailed(e);
      return response;
    }
  }

  /** A refusal's body, told of once at its end, its failure or its closing. */
  private static final class Refusal extends ForwardingSource {
    private final Request request;
    private final Response response;
    private final Buffer copy = new Buffer();
    private boolean tooLong;
    private boolean told;

    Refusal(Source body, Request request, Response response) {
      super(body);
      this.request = request;
      this.response = response;
    }

    @Override
    public long read(Buffer sink, long byteCount) throws IOException {
      long read;
      try {
        read = super.read(sink, byteCount);
      } catch (IOException | RuntimeException e) {
        tell();
        throw e;
      }
      if (read == -1) {
        tell();
      } else if (!told && !tooLong) {
        tooLong = copy.size() + read > MAX_BODY;
        // The bytes just read are the last [read] of the sink.
        if (!tooLong) sink.copyTo(copy, sink.size() - read, read);
      }
      return read;
    }

    @Override
    public void close() throws IOException {
      try {
        super.close();
      } finally {
        tell();
      }
    }

    void tell() {
      if (told) return;
      told = true;
      try {
        RefusedSignIn.report(
            request.method(), request.url().toString(), response.code(), tooLong ? null : text());
      } catch (RuntimeException | LinkageError e) {
        HttpInspector.inspectorFailed(e);
      }
    }

    /** What the app read of it; null when that is no text. */
    private String text() {
      HttpInspector.Decoded decoded =
          HttpInspector.decode(copy.readByteArray(), response.header("Content-Encoding"));
      return decoded.encoding() == null ? HttpInspector.utf8(decoded.bytes()) : null;
    }
  }
}
