package ee.schimke.composeai.simulator;

import android.content.Context;
import android.content.pm.PackageInfo;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Arrays;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Named full-state snapshots, as an emulator's Quick Boot snapshots or {@code simctl clone}: the
 * {@code snapshot} command saves what {@code snapshotData} copies (the app's data directory,
 * external storage, Play services' data and runtime permissions) under a name, and {@code launch
 * --from-snapshot <name>} starts a fresh simulator from it, before {@code Application.onCreate()}.
 *
 * <p>Snapshots live under {@code <root>/<package>/<name>/}: the root is {@value #DIR_PROPERTY}
 * (the CLI passes it), else {@code $XDG_STATE_HOME/android-simulator/snapshots}, else {@code
 * ~/.local/state/android-simulator/snapshots}. Each holds {@value #META} (the app's version when it
 * was saved, which a restore of another version warns about) and, when the launch had {@code
 * --state} fixtures, {@value #STATE}.
 */
public final class SnapshotStore {

  public static final String DIR_PROPERTY = "composeai.simulator.snapshotsDir";

  /** The launch's merged {@code --state} document. */
  static final String STATE_PROPERTY = "composeai.simulator.state";

  public static final String META = "snapshot.json";
  public static final String STATE = "state.json";

  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

  private SnapshotStore() {}

  public static File root() {
    String configured = System.getProperty(DIR_PROPERTY);
    if (configured != null && !configured.isEmpty()) return new File(configured);
    String state = System.getenv("XDG_STATE_HOME");
    File base =
        state != null && !state.isEmpty()
            ? new File(state)
            : new File(System.getProperty("user.home"), ".local/state");
    return new File(base, "android-simulator/snapshots");
  }

  public static String checkName(String name) {
    if (name == null || !NAME.matcher(name).matches()) {
      throw new IllegalArgumentException(
          "a snapshot name is letters, digits, '.', '_' and '-', not " + name);
    }
    return name;
  }

  public static File dir(String pkg, String name) {
    return new File(new File(root(), pkg), checkName(name));
  }

  /** The app's version and what the snapshot is, for {@value #META}. */
  public static JSONObject meta(Context app, String name) throws JSONException {
    JSONObject meta =
        new JSONObject()
            .put("name", name)
            .put("package", app.getPackageName())
            .put("savedAt", Instant.now().toString())
            .put("sdk", android.os.Build.VERSION.SDK_INT);
    PackageInfo info = packageInfo(app);
    if (info != null) {
      meta.put("versionCode", info.getLongVersionCode());
      if (info.versionName != null) meta.put("versionName", info.versionName);
    }
    return meta;
  }

  private static PackageInfo packageInfo(Context app) {
    try {
      return app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
    } catch (Exception e) {
      return null;
    }
  }

  /** What {@code snapshotData} does, into [to]; the caller's. */
  public interface Saver {
    JSONObject save(File to) throws Exception;
  }

  /**
   * Saves a snapshot [name]: into a fresh sibling directory first, which then replaces any older
   * one of that name only when [overwrite] says so.
   */
  public static JSONObject save(Context app, String name, boolean overwrite, Saver saver)
      throws Exception {
    File target = dir(app.getPackageName(), name);
    if (target.exists() && !overwrite) {
      throw new IllegalArgumentException(
          "a snapshot named " + name + " exists; send \"overwrite\":true to replace it");
    }
    File parent = target.getParentFile();
    parent.mkdirs();
    File staging = new File(parent, "." + name + ".saving-" + System.nanoTime());
    try {
      JSONObject saved = saver.save(staging);
      JSONObject meta = meta(app, name);
      write(new File(staging, META), meta.toString(2));
      String state = System.getProperty(STATE_PROPERTY);
      if (state != null && !state.isEmpty()) write(new File(staging, STATE), state);
      if (target.exists()) deleteTree(target);
      Files.move(staging.toPath(), target.toPath());
      return meta.put("path", target.getAbsolutePath())
          .put("files", saved.optInt("files", 0))
          .put("state", new File(target, STATE).isFile());
    } finally {
      if (staging.exists()) deleteTree(staging);
    }
  }

  /** The snapshots of this app, or of every package when [all]. */
  public static JSONObject list(Context app, boolean all) throws JSONException {
    JSONArray out = new JSONArray();
    File[] packages =
        all ? root().listFiles(File::isDirectory) : new File[] {new File(root(), app.getPackageName())};
    long version = versionCode(app);
    if (packages != null) {
      Arrays.sort(packages);
      for (File pkg : packages) {
        File[] snapshots = pkg.listFiles(f -> f.isDirectory() && !f.getName().startsWith("."));
        if (snapshots == null) continue;
        Arrays.sort(snapshots);
        for (File snapshot : snapshots) {
          JSONObject meta = readMeta(snapshot);
          if (meta == null) meta = new JSONObject().put("name", snapshot.getName());
          meta.put("package", pkg.getName()).put("path", snapshot.getAbsolutePath());
          meta.put("state", new File(snapshot, STATE).isFile());
          if (pkg.getName().equals(app.getPackageName()) && meta.has("versionCode")) {
            meta.put("sameVersion", meta.getLong("versionCode") == version);
          }
          out.put(meta);
        }
      }
    }
    return new JSONObject().put("snapshots", out).put("root", root().getAbsolutePath());
  }

  public static JSONObject delete(Context app, String name) throws IOException, JSONException {
    File target = dir(app.getPackageName(), name);
    if (!target.isDirectory()) throw new IllegalArgumentException("no snapshot named " + name);
    deleteTree(target);
    return new JSONObject().put("deleted", name);
  }

  /**
   * At a restore from [from]: a warning on stderr, returned too, when the snapshot was saved by
   * another version of the app, whose data it may not read as this one does.
   */
  public static String checkVersion(Context app, File from) {
    JSONObject meta = readMeta(from);
    if (meta == null || !meta.has("versionCode")) return null;
    long saved = meta.optLong("versionCode");
    long now = versionCode(app);
    String pkg = meta.optString("package", app.getPackageName());
    String warning = null;
    if (!pkg.equals(app.getPackageName())) {
      warning = "the snapshot " + from + " is " + pkg + "'s, not " + app.getPackageName() + "'s";
    } else if (now >= 0 && saved != now) {
      warning =
          "the snapshot "
              + meta.optString("name", from.getName())
              + " was saved by versionCode "
              + saved
              + "; this is "
              + now;
    }
    if (warning != null) System.err.println("compose-preview: warning: " + warning);
    return warning;
  }

  private static long versionCode(Context app) {
    PackageInfo info = packageInfo(app);
    return info == null ? -1 : info.getLongVersionCode();
  }

  public static JSONObject readMeta(File dir) {
    File file = new File(dir, META);
    if (!file.isFile()) return null;
    try {
      return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    } catch (IOException | JSONException e) {
      return null;
    }
  }

  private static void write(File file, String text) throws IOException {
    Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
  }

  private static void deleteTree(File file) throws IOException {
    File[] children = file.listFiles();
    if (children != null) for (File child : children) deleteTree(child);
    Files.deleteIfExists(file.toPath());
  }
}
