package ee.schimke.composeai.simulator.inspect;

import java.io.InputStream;
import java.util.List;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.json.JSONObject;

/**
 * Runs inside {@link HttpInspectorTest}'s loader, where OkHttp's {@code RealCall} is the rewritten
 * one: the app's side of a launch, as plain calls.
 */
public final class InspectorDriver {
  private InspectorDriver() {}

  /** A client with one network interceptor of the app's own, which must keep running. */
  static final int[] appInterceptorRuns = new int[1];

  private static final OkHttpClient client =
      new OkHttpClient.Builder()
          .addNetworkInterceptor(
              (Interceptor)
                  chain -> {
                    appInterceptorRuns[0]++;
                    return chain.proceed(chain.request());
                  })
          .build();

  public static void record(boolean on) {
    HttpInspector.record(on);
  }

  public static void clear() {
    HttpInspector.clear();
    HttpReplay.reset();
    HttpReplay.setMissListener(null);
    appInterceptorRuns[0] = 0;
  }

  public static void setMissListener(java.util.function.Consumer<String> listener) {
    HttpReplay.setMissListener(listener);
  }

  public static int appInterceptorRuns() {
    return appInterceptorRuns[0];
  }

  /** The client's own list is never the inspector's. */
  public static int clientNetworkInterceptors() {
    return client.networkInterceptors().size();
  }

  public static int clientInterceptors() {
    return client.interceptors().size();
  }

  public static String get(String url) throws Exception {
    try (Response r = client.newCall(new Request.Builder().url(url).build()).execute()) {
      return r.body().string();
    }
  }

  /** The body, and what {@link RefusedSignIn} logged, of a request with [authorization]. */
  public static List<String> getAuthorized(String url, String authorization) throws Exception {
    List<String> out = new java.util.concurrent.CopyOnWriteArrayList<>();
    java.util.function.Consumer<String> logcat = RefusedSignIn.log;
    RefusedSignIn.log = out::add;
    Request request =
        new Request.Builder().url(url).header("Authorization", authorization).build();
    try (Response r = client.newCall(request).execute()) {
      out.add(0, r.body().string());
      return out;
    } finally {
      RefusedSignIn.log = logcat;
    }
  }

  /**
   * Milliseconds to close a response to a request with [authorization] unread, and what {@link
   * RefusedSignIn} had logged by then.
   */
  public static List<Object> closeUnread(String url, String authorization) throws Exception {
    List<Object> out = new java.util.concurrent.CopyOnWriteArrayList<>();
    java.util.function.Consumer<String> logcat = RefusedSignIn.log;
    RefusedSignIn.log = out::add;
    Request request =
        new Request.Builder().url(url).header("Authorization", authorization).build();
    long started = System.nanoTime();
    try {
      client.newCall(request).execute().close();
      out.add(0, (System.nanoTime() - started) / 1_000_000);
      return out;
    } finally {
      RefusedSignIn.log = logcat;
    }
  }

  public static String getStatusAndBody(String url) throws Exception {
    try (Response r = client.newCall(new Request.Builder().url(url).build()).execute()) {
      String cookie = r.header("Set-Cookie");
      return r.code() + "|" + (cookie == null ? "" : cookie) + "|" + r.body().string();
    }
  }

  public static String post(String url, String json) throws Exception {
    RequestBody body = RequestBody.create(json, MediaType.get("application/json"));
    try (Response r = client.newCall(new Request.Builder().url(url).post(body).build()).execute()) {
      return r.body().string();
    }
  }

  /**
   * Milliseconds to the first [n] bytes of a body the server is still sending, then reads the rest
   * once [release] has let the server send it.
   */
  public static long readFirst(String url, int n, Runnable release) throws Exception {
    long started = System.nanoTime();
    try (Response r = client.newCall(new Request.Builder().url(url).build()).execute()) {
      InputStream in = r.body().byteStream();
      // Not readNBytes: its last read asks for 0 bytes, which okio's stream answers by waiting
      // for more.
      byte[] first = new byte[n];
      for (int got = 0; got < n; ) {
        int read = in.read(first, got, n - got);
        if (read < 0) throw new AssertionError("short body");
        got += read;
      }
      long ms = (System.nanoTime() - started) / 1_000_000;
      release.run();
      in.readAllBytes();
      return ms;
    }
  }

  public static List<HttpExchange> exchanges() {
    return HttpInspector.exchanges();
  }

  public static String command(String json) throws Exception {
    return HttpInspector.command(new JSONObject(json)).toString();
  }
}
