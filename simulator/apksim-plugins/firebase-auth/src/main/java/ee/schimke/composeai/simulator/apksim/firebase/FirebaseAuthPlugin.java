package ee.schimke.composeai.simulator.apksim.firebase;

import android.app.Application;
import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.firebase.BuiltInAuthEmulator;
import ee.schimke.composeai.simulator.firebase.FirebaseEmulatorConfig;
import ee.schimke.composeai.simulator.firebase.FirebaseEmulatorWiring;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The simulator's own Firebase Auth emulator, for an app on apksim that bundles {@code FirebaseAuth} under its own name.
 * The app's SDK is pointed at it as an app does itself, with {@code useEmulator()}, once {@code FirebaseInitProvider} has
 * made the {@code FirebaseApp}. README.md.
 */
public final class FirebaseAuthPlugin implements ApksimPlugin {
  private static final FirebaseEmulatorConfig.Service AUTH = FirebaseEmulatorConfig.Service.AUTH;

  private volatile PluginContext context;
  private volatile Application app;

  /** One for all the tests of a run: the app's own {@code FirebaseAuth} is a static, so it stays pointed at it. */
  private volatile BuiltInAuthEmulator emulator;

  /** What {@link FirebaseEmulatorWiring} last said of the app's Auth, or null when it is not to be on the emulator. */
  private volatile String wiring;

  /** What {@code firebase-auth on} or {@code off} chose, in this start or one before it; null when nobody did. */
  private volatile Boolean chosen;

  @Override
  public void onInstall(PluginContext context) throws Exception {
    this.context = context;
    app = context.application();
    if (!FirebaseEmulatorWiring.bundles(app.getClassLoader(), AUTH)) return;
    if (emulator == null) {
      emulator = new BuiltInAuthEmulator(this::projectId, () -> this.context.currentTimeMillis(), this::save);
    }
    context.addCommand("firebase-auth", this::command);
    load();
    if (chosen == null && "false".equals(context.options().get("on"))) return;
    wiring = "notInitialized";
    // For an app that makes its FirebaseApp itself in onCreate, or that has no logging left in it.
    context.postOnMain(this::wire);
  }

  /** {@code Log.i}. */
  @Override
  public void onCall(String className, String method, Object[] args) {
    if (args.length > 0 && "FirebaseInitProvider".equals(args[0])) wire();
  }

  @Override
  public void onReset() {
    if (emulator != null) emulator.reset();
    chosen = null;
    wiring = null;
  }

  /** Points the app's Auth at the emulator, if it is to be there and is not yet. */
  private synchronized void wire() {
    if (!"notInitialized".equals(wiring)) return;
    try {
      FirebaseEmulatorConfig.HostPort at = emulator.start();
      wiring = FirebaseEmulatorWiring.wireOne(app, app.getClassLoader(), AUTH, at).optString("status");
    } catch (IOException e) {
      wiring = "error: " + e.getMessage();
    }
    if (!"wired".equals(wiring) && !"notInitialized".equals(wiring)) {
      System.err.println("[firebase-auth] the app's Firebase Auth is not on the emulator: " + wiring);
    }
  }

  private String command(String[] args) throws JSONException {
    String asked = args.length == 1 ? "" : args.length == 2 ? args[1] : "?";
    switch (asked) {
      case "" -> {}
      case "on" -> {
        if (!"wired".equals(wiring)) {
          wiring = "notInitialized";
          wire();
          if (!"wired".equals(wiring)) {
            throw new IllegalStateException("the app's Firebase Auth could not be pointed at the emulator: " + wiring);
          }
        }
        choose(true);
      }
      // Firebase has no way back from an emulator, so an app that is on it stays there, refused.
      case "off" -> choose(false);
      default -> throw new IllegalArgumentException("usage: firebase-auth [on|off]");
    }
    boolean wired = "wired".equals(wiring);
    JSONObject answer = new JSONObject()
        .put("on", wired && emulator.enabled())
        .put("wiring", wiring == null ? "off" : wiring)
        .put("projectId", projectId())
        .put("users", users(emulator.save()));
    if (wired) answer.put("at", address()).put("signedIn", signedIn());
    return answer.toString();
  }

  /** The uid of the app's current user, NULL when it has none, or null when R8 renamed what says so: then nothing is said. */
  private Object signedIn() {
    try {
      Class<?> type = Class.forName("com.google.firebase.auth.FirebaseAuth", true, app.getClassLoader());
      Object uid = type.getMethod("getUid").invoke(type.getMethod("getInstance").invoke(null));
      return uid == null ? JSONObject.NULL : uid;
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private void choose(boolean on) {
    chosen = on;
    emulator.setEnabled(on);
    save();
  }

  private String address() {
    try {
      return emulator.start().authority();
    } catch (IOException e) {
      return "error: " + e.getMessage();
    }
  }

  /** The accounts of {@code saved}, without the passwords' hashes. */
  private static JSONArray users(JSONObject saved) throws JSONException {
    JSONArray users = saved.getJSONArray("users");
    for (int i = 0; i < users.length(); i++) users.getJSONObject(i).remove("passwordHash");
    return users;
  }

  private String projectId() {
    String own = FirebaseEmulatorWiring.readAppOptions(app, app.getClassLoader()).optString("projectId");
    return own.isEmpty() ? "demo-simulator" : own;
  }

  /** In the app's data, so that an app still signed in after a restart finds its account, and `--fresh` clears both. */
  private Path file() {
    return app.getDataDir().toPath().resolve("apksim.firebase-auth.json");
  }

  private void load() throws IOException {
    if (!Files.exists(file())) return;
    try {
      JSONObject saved = new JSONObject(Files.readString(file()));
      emulator.load(saved);
      if (saved.has("chosen")) chosen = saved.getBoolean("chosen");
    } catch (JSONException | RuntimeException e) {
      emulator.reset();
      System.err.println("[firebase-auth] " + file() + " is not readable, so there are no accounts: " + e);
    }
  }

  private synchronized void save() {
    try {
      String now = emulator.save().putOpt("chosen", chosen).toString();
      Path written = file().resolveSibling(file().getFileName() + ".tmp");
      Files.writeString(written, now);
      Files.move(written, file(), StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException | JSONException e) {
      System.err.println("[firebase-auth] the accounts are not kept: " + e);
    }
  }
}
