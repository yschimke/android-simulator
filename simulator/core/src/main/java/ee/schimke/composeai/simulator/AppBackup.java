package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.res.XmlResourceParser;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.util.ReflectionHelpers;

/**
 * Android's backup, as {@code adb shell bmgr backupnow} and a phone restore make it: the {@code
 * backup} command writes the app's backup set, and the CLI's {@code restore} starts the app from
 * one on a "new phone" (a fresh simulator: an empty keystore, no {@code noBackupFilesDir}).
 *
 * <p>What is backed up is what the platform's auto backup would take, from the manifest:
 *
 * <ul>
 *   <li>{@code android:allowBackup="false"}: no cloud backup; a device-to-device transfer still
 *       copies the app when it targets Android 12 (API 31) or later, and nothing moves below that.
 *   <li>{@code android:dataExtractionRules} (targeting API 31+): its {@code <cloud-backup>} or
 *       {@code <device-transfer>} section, a missing section meaning everything; {@code
 *       disableIfNoEncryptionCapabilities="true"} turns cloud backup off on a device without a
 *       screen lock ({@code biometric} {@code secure}).
 *   <li>Otherwise {@code android:fullBackupContent}: its rules for both ({@code "false"}: none).
 *   <li>Never: {@code cache/}, {@code code_cache/}, {@code no_backup/} ({@code noBackupFilesDir}),
 *       {@code lib/}; the {@code external} domain is {@code getExternalFilesDir(null)} alone. A cloud backup over 25 MB is refused, as Android's
 *       transport refuses it.
 *   <li>A key/value {@code android:backupAgent} (without {@code fullBackupOnly}) is the app's own
 *       code to run; that is not simulated, and the command says so.
 * </ul>
 *
 * <p>The set is laid out as a {@code snapshotData} snapshot ({@code data/}, {@code external/}),
 * with {@link PlayServicesData#FILE_NAME} (what of Block Store and Restore Credentials moves with
 * it) and {@value #MANIFEST} (what was included and why the rest was not).
 */
final class AppBackup {

  static final String MANIFEST = "backup.json";

  /** The set's copy of the external domain, {@code getExternalFilesDir(null)}. */
  static final String EXTERNAL_FILES = "external-files";
  private static final String ANDROID = "http://schemas.android.com/apk/res/android";
  static final long CLOUD_QUOTA_BYTES = 25L * 1024 * 1024;

  private static final List<String> ALWAYS_EXCLUDED =
      Arrays.asList("cache", "code_cache", "no_backup", "lib");

  private final Application app;

  AppBackup(Application app) {
    this.app = app;
  }

  /** The manifest's backup attributes. */
  static final class Manifest {
    boolean allowBackup = true;
    int fullBackupContent; // 0 none, -1 "false", else an xml resource
    int dataExtractionRules;
    String backupAgent;
    boolean fullBackupOnly;
    int targetSdk;
  }

  Manifest manifest() {
    Manifest m = new Manifest();
    m.targetSdk = app.getApplicationInfo().targetSdkVersion;
    try (XmlResourceParser parser = app.getAssets().openXmlResourceParser("AndroidManifest.xml")) {
      for (int event = parser.getEventType();
          event != XmlResourceParser.END_DOCUMENT;
          event = parser.next()) {
        if (event != XmlResourceParser.START_TAG || !"application".equals(parser.getName())) {
          continue;
        }
        m.allowBackup = parser.getAttributeBooleanValue(ANDROID, "allowBackup", true);
        String content = parser.getAttributeValue(ANDROID, "fullBackupContent");
        int contentRes = parser.getAttributeResourceValue(ANDROID, "fullBackupContent", 0);
        if (contentRes != 0) m.fullBackupContent = contentRes;
        else if ("false".equals(content)) m.fullBackupContent = -1;
        m.dataExtractionRules = parser.getAttributeResourceValue(ANDROID, "dataExtractionRules", 0);
        String agent = parser.getAttributeValue(ANDROID, "backupAgent");
        if (agent != null && !agent.isEmpty()) {
          m.backupAgent = agent.startsWith(".") ? app.getPackageName() + agent : agent;
        }
        m.fullBackupOnly = parser.getAttributeBooleanValue(ANDROID, "fullBackupOnly", false);
        break;
      }
    } catch (Exception e) {
      System.err.println("compose-preview: could not read the manifest's backup attributes: " + e);
    }
    return m;
  }

  /** The {@code backup} command: {@code to}, {@code transport} ({@code cloud}, {@code d2d}). */
  JSONObject command(JSONObject c) throws JSONException, IOException {
    PlayServicesData.Move move = PlayServicesData.Move.parse(c.optString("transport", "cloud"));
    if (move == PlayServicesData.Move.DEVICE) {
      throw new IllegalArgumentException("a backup's transport is cloud, d2d or reinstall");
    }
    File to = new File(c.getString("to")).getAbsoluteFile();
    DataSnapshots.checkTarget(to);
    return backup(to, move);
  }

  JSONObject backup(File to, PlayServicesData.Move move) throws JSONException, IOException {
    boolean cloud = move != PlayServicesData.Move.DEVICE_TRANSFER;
    Manifest m = manifest();
    boolean secure = deviceSecure();
    Protocol.Json result =
        new Protocol.Json()
            .put("hostPath", to.getPath())
            .put("transport", move.wire())
            .put("allowBackup", m.allowBackup)
            .put("targetSdk", m.targetSdk)
            .put("deviceSecure", secure);
    File externalFiles = app.getExternalFilesDir(null);
    if (externalFiles != null) result.put("externalFilesDir", externalFiles.getPath());
    if (m.backupAgent != null) result.put("backupAgent", m.backupAgent);

    // Which rules, or why there is no app data in the set.
    String disabled = null;
    String source;
    BackupRules rules = BackupRules.all();
    if (m.backupAgent != null && !m.fullBackupOnly) {
      disabled =
          "a key/value android:backupAgent backs up what its onBackup writes, which the simulator"
              + " does not run (set android:fullBackupOnly=\"true\" to use auto backup)";
      source = "backupAgent";
    } else if (!m.allowBackup && (cloud || m.targetSdk < 31)) {
      disabled =
          cloud
              ? "android:allowBackup=\"false\": no cloud backup"
              : "android:allowBackup=\"false\" below targetSdk 31: no device-to-device transfer";
      source = "allowBackup";
    } else if (m.targetSdk >= 31 && m.dataExtractionRules != 0) {
      String section = cloud ? "cloud-backup" : "device-transfer";
      source = "dataExtractionRules <" + section + ">";
      result.put("rulesResource", app.getResources().getResourceName(m.dataExtractionRules));
      BackupRules parsed = parse(m.dataExtractionRules, section);
      if (parsed == null) {
        source = "dataExtractionRules (no <" + section + ">: everything)";
      } else {
        rules = parsed;
        if (cloud && parsed.disableIfNoEncryption && !secure) {
          disabled =
              "<cloud-backup disableIfNoEncryptionCapabilities=\"true\"> and no screen lock (set"
                  + " one with {\"cmd\":\"biometric\",\"secure\":true})";
        }
      }
    } else if (m.fullBackupContent == -1) {
      disabled = "android:fullBackupContent=\"false\"";
      source = "fullBackupContent";
    } else if (m.fullBackupContent != 0) {
      source = "fullBackupContent";
      result.put("rulesResource", app.getResources().getResourceName(m.fullBackupContent));
      BackupRules parsed = parse(m.fullBackupContent, null);
      if (parsed != null) rules = parsed;
    } else {
      source = "default (everything)";
    }
    result.put("rules", source);

    List<String> flags = new ArrayList<>();
    if (cloud && secure) flags.add(BackupRules.CLIENT_SIDE_ENCRYPTION);
    if (!cloud) flags.add(BackupRules.DEVICE_TO_DEVICE);

    Files.createDirectories(to.toPath());
    JSONArray included = new JSONArray();
    JSONArray excluded = new JSONArray();
    long bytes = 0;
    if (disabled == null) {
      List<Candidate> candidates = candidates();
      for (Candidate candidate : candidates) {
        String why = candidate.alwaysExcluded;
        if (why == null && !rules.selects(candidate.domain, candidate.path, flags)) {
          why = "rules";
        }
        String shown = candidate.domain + ":" + candidate.path;
        if (why != null) {
          excluded.put(new JSONObject().put("file", shown).put("why", why));
        } else {
          included.put(shown);
          bytes += candidate.file.length();
        }
      }
      if (cloud && bytes > CLOUD_QUOTA_BYTES) {
        disabled =
            "the backup is "
                + bytes
                + " bytes, over the cloud transport's 25 MB quota: nothing is backed up";
        included = new JSONArray();
      } else {
        for (Candidate candidate : candidates) {
          if (candidate.alwaysExcluded != null) continue;
          if (!rules.selects(candidate.domain, candidate.path, flags)) continue;
          Path target = to.toPath().resolve(candidate.setPath);
          Files.createDirectories(target.getParent());
          Files.copy(candidate.file.toPath(), target, StandardCopyOption.REPLACE_EXISTING);
        }
      }
    }
    if (disabled != null) result.put("disabled", disabled);
    result.put("files", included.length()).put("bytes", disabled == null ? bytes : 0);
    result.put("included", included).put("excluded", excluded);

    // Play services backs up its own data, whatever the app's backup settings.
    int playServices = PlayServicesData.writeTo(to, move);
    JSONObject gms = PlayServicesData.save(move);
    result.put("playServices", gms);

    Files.write(
        new File(to, MANIFEST).toPath(),
        result.object().toString(2).getBytes(StandardCharsets.UTF_8));
    return result.put("playServicesStores", playServices).object();
  }

  private BackupRules parse(int xml, String section) {
    try (XmlResourceParser parser = app.getResources().getXml(xml)) {
      return BackupRules.parse(parser, section);
    } catch (Exception e) {
      throw new IllegalStateException(
          "could not read " + app.getResources().getResourceName(xml) + ": " + e, e);
    }
  }

  private boolean deviceSecure() {
    try {
      KeyguardManager keyguard = app.getSystemService(KeyguardManager.class);
      return keyguard != null && keyguard.isDeviceSecure();
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** A file the backup might take: its domain, its path there, and where it goes in the set. */
  private static final class Candidate {
    final String domain;
    final String path;
    final File file;
    final String setPath;
    final String alwaysExcluded;

    Candidate(String domain, String path, File file, String setPath, String alwaysExcluded) {
      this.domain = domain;
      this.path = path;
      this.file = file;
      this.setPath = setPath;
      this.alwaysExcluded = alwaysExcluded;
    }
  }

  private List<Candidate> candidates() throws IOException {
    List<Candidate> out = new ArrayList<>();
    File dataDir = app.getDataDir();
    for (File file : walk(dataDir)) {
      String rel = dataDir.toPath().relativize(file.toPath()).toString().replace('\\', '/');
      String top = rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : rel;
      String rest = rel.contains("/") ? rel.substring(rel.indexOf('/') + 1) : "";
      String domain;
      String path;
      switch (top) {
        case "files":
          domain = "file";
          path = rest;
          break;
        case "databases":
          domain = "database";
          path = rest;
          break;
        case "shared_prefs":
          domain = "sharedpref";
          path = rest;
          break;
        default:
          domain = "root";
          path = rel;
      }
      String never =
          ALWAYS_EXCLUDED.contains(top) && rel.contains("/")
              ? top + "/ is never backed up"
              : null;
      out.add(new Candidate(domain, path, file, "data/" + rel, never));
    }
    // The external domain: getExternalFilesDir(null), its paths relative to it, kept in the set's
    // EXTERNAL_FILES and put back there (AppFiles.restore). The app's external cache is not in it.
    File external = app.getExternalFilesDir(null);
    if (external != null && external.isDirectory()) {
      for (File file : walk(external)) {
        String rel = external.toPath().relativize(file.toPath()).toString().replace('\\', '/');
        out.add(new Candidate("external", rel, file, EXTERNAL_FILES + "/" + rel, null));
      }
    }
    return out;
  }

  private static List<File> walk(File root) throws IOException {
    if (!root.isDirectory()) return Collections.emptyList();
    List<File> files = new ArrayList<>();
    try (Stream<Path> walk = Files.walk(root.toPath())) {
      walk.filter(Files::isRegularFile).sorted().forEach(p -> files.add(p.toFile()));
    }
    return files;
  }

  /**
   * After a restore from a backup set (one with {@value #MANIFEST}), before the application starts:
   * the app's full-backup {@code BackupAgent}'s {@code onRestoreFinished}, as the backup manager
   * calls it on a restored phone. This is where the Restore Credentials guide has an app read its
   * restore key. Returns the agent's class name, or null when there is none to call.
   */
  static String runRestoreAgent(Application app, File from) {
    if (!new File(from, MANIFEST).isFile()) return null;
    String agent = new AppBackup(app).manifest().backupAgent;
    if (agent == null) return null;
    try {
      Object instance =
          Class.forName(agent, true, app.getClassLoader()).getDeclaredConstructor().newInstance();
      ReflectionHelpers.callInstanceMethod(
          android.app.backup.BackupAgent.class,
          instance,
          "attach",
          ReflectionHelpers.ClassParameter.from(Context.class, app));
      android.app.backup.BackupAgent backupAgent = (android.app.backup.BackupAgent) instance;
      backupAgent.onCreate();
      backupAgent.onRestoreFinished();
      backupAgent.onDestroy();
      return agent;
    } catch (Throwable e) {
      System.err.println("compose-preview: the app's backup agent " + agent + " failed: " + e);
      e.printStackTrace();
      // An incomplete restore, as a failed file copy is: startup.restoreError, so the CLI keeps
      // the backup set for another try rather than deleting the only copy.
      System.setProperty(
          Startup.RESTORE_ERROR_PROPERTY, "the backup agent " + agent + " failed: " + e);
      return agent + " (failed: " + e + ")";
    }
  }
}
