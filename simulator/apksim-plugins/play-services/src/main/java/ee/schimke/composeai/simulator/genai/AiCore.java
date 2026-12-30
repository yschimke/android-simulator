package ee.schimke.composeai.simulator.genai;

import android.app.Application;
import android.content.ComponentName;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.LaunchState;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * AICore, the system app that has Gemini Nano: ML Kit's GenAI clients in the app bind its service, and {@link OnDeviceModel} answers. A prompt that
 * waits for whoever drives the app is a line on stderr, {@value #MARK} and JSON, and {@code genai BASE64} is the simulator's {@code genai} command.
 *
 * <p>It is in the package of the model, whose classes the plugin's JAR has a copy of.
 */
public final class AiCore {
  /** AgloseGenAi.MARK reads it. */
  static final String MARK = "[genai] ";

  /** {@code --plugin-opt play-services.state=FILE}: the state before the app's first line, as {@code --state} has it. */
  private static final String STATE = "state";

  private static final String PACKAGE = "com.google.android.aicore";

  /** The clients try the first, and the other when a device has no such service. */
  private static final String SERVICE = "com.google.android.apps.aicore.service.multiuser.AiCoreMultiUserService";

  /** ML Kit takes system prompts to AICore from 457627 on. */
  private static final int VERSION = 500_000;

  /** stderr itself, whatever the app has made of System.err. */
  private static final PrintStream OUT = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);

  private static OnDeviceModel model;

  private AiCore() {}

  public static void install(PluginContext context) {
    Application app = context.application();
    reset();
    state(context.options().get(STATE));
    model = OnDeviceModel.install();
    model.setListener(AiCore::say);
    ComponentName service = new ComponentName(PACKAGE, SERVICE);
    context.addPackage(aiCore(app), List.of(), List.of(resolved(app)));
    PlayServices.serve("genai", service, intent -> intent != null && service.equals(intent.getComponent()), intent -> new AiCoreService.Provider());
    PlayServices.command("genai", AiCore::command);
  }

  public static void reset() {
    if (model != null) model.shutdown();
    model = null;
  }

  private static void state(String file) {
    if (file == null) return;
    try {
      LaunchState.load(new JSONObject(Files.readString(Path.of(file))));
    } catch (IOException | JSONException e) {
      throw new IllegalArgumentException("the state in " + file + ": " + e.getMessage(), e);
    }
  }

  /** ARGS begins with the command's own name. */
  private static String command(String[] args) throws JSONException {
    if (args.length > 2) return "error: usage: genai [BASE64 of the command's JSON]";
    JSONObject asked =
        args.length == 1 ? new JSONObject() : new JSONObject(new String(Base64.getDecoder().decode(args[1]), StandardCharsets.UTF_8));
    try {
      return OnDeviceModel.current().command(asked).toString();
    } catch (IllegalArgumentException | IllegalStateException | JSONException e) {
      return "error: " + e.getMessage();
    }
  }

  private static void say(JSONObject event) {
    try {
      OUT.println(MARK + event.put("event", "genai"));
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static PackageInfo aiCore(Application app) {
    PackageInfo info = new PackageInfo();
    info.packageName = PACKAGE;
    info.versionName = "simulated";
    info.setLongVersionCode(VERSION);
    info.applicationInfo = application(app);
    return info;
  }

  private static ApplicationInfo application(Application app) {
    ApplicationInfo info = new ApplicationInfo();
    info.packageName = PACKAGE;
    info.name = PACKAGE;
    info.enabled = true;
    info.dataDir = GmsPackages.dataDir(app, PACKAGE);
    info.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
    return info;
  }

  private static ResolveInfo resolved(Application app) {
    ServiceInfo service = new ServiceInfo();
    service.packageName = PACKAGE;
    service.name = SERVICE;
    service.applicationInfo = application(app);
    service.exported = true;
    service.enabled = true;
    ResolveInfo resolved = new ResolveInfo();
    resolved.serviceInfo = service;
    return resolved;
  }
}
