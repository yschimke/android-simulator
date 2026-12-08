package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.stdio.ProcessStreams;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A pooled simulator's wait for its app: the sandbox's half of {@code LaunchMain}'s pooled launch.
 *
 * <p>A pooled simulator JVM is started before anyone has chosen an app: it builds Robolectric's
 * sandbox for its SDK with no APK on the class path and loads the framework's classes, then sends
 * {@code {"event":"pooled"}} and waits here for one line on stdin:
 *
 * <pre>
 * {"bind":{"apk":"/…/app.apk","classes":["/…/classes.jar"],"properties":{…}}}
 * </pre>
 *
 * The properties are set first (the session's: its data, its network, {@code java.library.path}
 * for the app's native libraries), then {@code LaunchMain} hands the jars to the sandbox's class
 * loader and the launch goes on as any other. Unlike a {@link Standby}, nothing of the app was
 * known when the JVM started, so one JVM serves any app of its SDK and device.
 *
 * <p>The line is read a byte at a time: the control channel's reader takes over stdin afterwards,
 * and must not find a buffer here holding its first command. End of input ends the JVM.
 */
public final class PooledBind {

  /** Set on a JVM started without an app, to wait for one. */
  public static final String PROPERTY = "composeai.simulator.pooled";

  /** The startup mark when the pooled JVM was ready to take an app. */
  static final String POOLED = "pooled";

  /** The startup mark when its app was bound. */
  static final String BOUND = "bound";

  /**
   * Says the JVM is ready, waits for its app, and sets the line's properties. Returns the APK,
   * then the class path's jars.
   */
  public static String[] await() {
    Startup.mark(POOLED);
    PrintStream out = ProcessStreams.OUT;
    out.println("{\"event\":\"pooled\"}");
    out.flush();
    String line = readLine(System.in);
    if (line == null) System.exit(0);
    String[] jars;
    try {
      jars = apply(line);
    } catch (JSONException | IllegalArgumentException e) {
      System.err.println("android-simulator: not a pooled bind line (" + e.getMessage() + "): " + line);
      System.exit(2);
      return null;
    }
    Startup.mark(BOUND);
    return jars;
  }

  /** Sets [line]'s properties and returns its APK and jars. */
  static String[] apply(String line) throws JSONException {
    JSONObject bind = new JSONObject(line).getJSONObject("bind");
    List<String> jars = new ArrayList<>();
    String apk = bind.getString("apk");
    if (apk.isEmpty()) throw new IllegalArgumentException("no apk");
    jars.add(apk);
    JSONArray classes = bind.optJSONArray("classes");
    for (int i = 0; classes != null && i < classes.length(); i++) jars.add(classes.getString(i));
    JSONObject properties = bind.optJSONObject("properties");
    if (properties != null) {
      for (Iterator<String> keys = properties.keys(); keys.hasNext(); ) {
        String key = keys.next();
        System.setProperty(key, properties.getString(key));
      }
    }
    return jars.toArray(new String[0]);
  }

  private static String readLine(InputStream in) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try {
      int b;
      while ((b = in.read()) >= 0) {
        if (b == '\n') return bytes.toString(StandardCharsets.UTF_8);
        bytes.write(b);
      }
    } catch (IOException e) {
      return null;
    }
    return null;
  }

  private PooledBind() {}
}
