package ee.schimke.composeai.simulator.inspect;

import java.io.IOException;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Tells {@link RefusedSignIn} of each request that carried a token of the simulator's and was
 * refused: the last network interceptor of every call. Any other call costs one header lookup, and
 * no call's request or response is changed.
 *
 * <p>The refusal's body is quoted only when its length is known and small, so nothing waits for a
 * server that is still sending.
 */
final class OkHttpSignInWatch implements Interceptor {

  static final OkHttpSignInWatch INSTANCE = new OkHttpSignInWatch();

  private static final int MAX_BODY = 64 << 10;

  private OkHttpSignInWatch() {}

  @Override
  public Response intercept(Interceptor.Chain chain) throws IOException {
    Request request = chain.request();
    Response response = chain.proceed(request);
    try {
      if (RefusedSignIn.refuses(response.code())
          && RefusedSignIn.simulated(request.header("Authorization"))) {
        RefusedSignIn.report(
            request.method(), request.url().toString(), response.code(), body(response));
      }
    } catch (RuntimeException | LinkageError e) {
      HttpInspector.inspectorFailed(e);
    }
    return response;
  }

  /** The body's text, left for the app to read too; null when it is not quoted. */
  private static String body(Response response) {
    long length = response.body().contentLength();
    if (length <= 0 || length > MAX_BODY) return null;
    try {
      HttpInspector.Decoded decoded =
          HttpInspector.decode(
              response.peekBody(length).bytes(), response.header("Content-Encoding"));
      return decoded.encoding() == null ? HttpInspector.utf8(decoded.bytes()) : null;
    } catch (IOException e) {
      // The app meets the same failure when it reads the body.
      return null;
    }
  }
}
