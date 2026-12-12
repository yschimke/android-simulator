package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowLog;

/**
 * Google Fonts from the host's cache ({@code composeai.simulator.fonts.dir}, read-only here), which
 * the simulator's host fills on demand: a font missing from it is asked for with a {@code font}
 * event, and found there once the host has fetched it. This JVM never writes the cache, which every
 * app on the host reads.
 *
 * <p>Two kinds of font: what Play services' fonts provider answers a Compose or View app's {@code
 * FontRequest} with ({@code play/<family>-<weight>[i].ttf}), and the files Flutter's {@code
 * google_fonts} package fetches from {@code fonts.gstatic.com} by their SHA-256 ({@code
 * gstatic/<sha256>.ttf}). A Flutter app's fetch has no network here, and fails: {@link
 * #watchFlutter} reads the failure {@code google_fonts} logs, has the font fetched, and puts it where
 * {@code google_fonts} looks first on its next try, the app's files directory; {@link #seedFlutter}
 * puts every font one app needed there for the next app before it starts.
 */
public final class GoogleFontsCache {
  static final String PROPERTY = "composeai.simulator.fonts.dir";
  static final String EVENT = "font";
  private static final String MISSING = ".missing";
  private static final long DAY_MILLIS = 24L * 60 * 60 * 1000;

  private static volatile Protocol protocol;
  private static volatile boolean watching;

  private GoogleFontsCache() {}

  /** Each font file this cache handed an app, by its display-list digest: its family's name. */
  private static final java.util.Map<String, String> FAMILIES =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** The paths {@link #FAMILIES} has read, so a file handed out again is not read again. */
  private static final java.util.Set<String> READ =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  /**
   * The Google Fonts family of the font file whose display-list digest ({@link
   * FontDigest}) is {@code digest}, where this cache handed the app that file; else null.
   * Text drawn in it names the family, which a frontend fetches from the host's cache, rather than
   * sending the file.
   */
  static String family(String digest) {
    return FAMILIES.get(digest);
  }

  /** Notes [font] as [family]'s, for {@link #family}; returns it. */
  static File handed(File font, String family) {
    if (font == null || family == null || !READ.add(font.getAbsolutePath())) return font;
    try {
      FAMILIES.put(FontDigest.of(Files.readAllBytes(font.toPath())), family);
    } catch (IOException e) {
      READ.remove(font.getAbsolutePath());
    }
    return font;
  }

  /** Forgets every file handed out: for a test that hands one out. */
  static void forgetHanded() {
    FAMILIES.clear();
    READ.clear();
  }

  /** The family of a {@code google_fonts} cache name ({@code Lobster Two_regular}), or null. */
  static String nameFamily(String name) {
    return name == null || !NAME.matcher(name).matches()
        ? null
        : name.substring(0, name.lastIndexOf('_'));
  }

  /** Where the host's events go: the session's control channel. */
  public static void attach(Protocol protocol) {
    GoogleFontsCache.protocol = protocol;
  }

  /** True when the host keeps a cache for this simulator. */
  public static boolean enabled() {
    return dir() != null;
  }

  private static File dir() {
    String path = System.getProperty(PROPERTY);
    return path == null || path.isEmpty() ? null : new File(path);
  }

  /** {@code family} at {@code weight}, maybe {@code italic}, as the cache names it. */
  public static String playName(String family, int weight, boolean italic) {
    return family.toLowerCase(Locale.ROOT).replace(' ', '-') + "-" + weight + (italic ? "i" : "");
  }

  /**
   * The Play services font for {@code family} at {@code weight}, maybe {@code italic}: from the
   * cache, else asked for and waited on for up to {@code waitMillis}. Null when the host has no
   * cache, the family is not a Google Fonts name, or the font did not come in time.
   */
  public static File play(String family, int weight, boolean italic, long waitMillis) {
    if (!family.matches("[A-Za-z0-9][A-Za-z0-9 ]{0,63}") || weight < 1 || weight > 1000) {
      return null;
    }
    JSONObject request = new JSONObject();
    try {
      request.put("source", "play").put("family", family).put("weight", weight);
      request.put("italic", italic);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return handed(
        await("play/" + playName(family, weight, italic) + ".ttf", request, waitMillis), family);
  }

  /**
   * The {@code google_fonts} file whose SHA-256 is {@code sha256}, as {@link #play}. With its
   * {@code google_fonts} cache {@code name} ({@code Lobster_regular}), the host also keeps the name
   * beside it ({@code <sha256>.name}), so a later launch of any Flutter app finds the font where
   * {@code google_fonts} looks first ({@link #seedFlutter}).
   */
  public static File gstatic(String sha256, String name, long waitMillis) {
    if (!sha256.matches("[0-9a-f]{64}")) return null;
    if (name != null && !NAME.matcher(name).matches()) name = null;
    JSONObject request = new JSONObject();
    try {
      request.put("source", "gstatic").put("sha256", sha256);
      if (name != null) request.put("name", name);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    File dir = dir();
    if (name != null && dir != null) {
      File font = new File(dir, "gstatic/" + sha256 + ".ttf");
      if (font.isFile() && !new File(dir, "gstatic/" + sha256 + ".name").isFile()) {
        // Kept, but not yet named: name it, and use it now.
        Protocol channel = protocol;
        if (channel != null && channel.enabled()) channel.event(EVENT, request);
        return handed(font, nameFamily(name));
      }
    }
    return handed(await("gstatic/" + sha256 + ".ttf", request, waitMillis), nameFamily(name));
  }

  /** A {@code google_fonts} cache name: its family, then its variant. */
  static final Pattern NAME =
      Pattern.compile("[A-Za-z0-9][A-Za-z0-9 -]{0,63}_(regular|italic|[1-9]00(italic)?)");

  /** The most named fonts {@link #seedFlutter} puts in one app. */
  static final int MAX_SEEDED = 64;

  /**
   * Before a Flutter app's Dart code runs: puts each named {@code google_fonts} file the cache
   * keeps in the app's {@code files} directory, where {@code google_fonts} looks before it fetches,
   * so a font any app has needed before draws on the first frame. Returns how many it put there.
   */
  public static int seedFlutter(File files) {
    File dir = dir();
    if (dir == null) return 0;
    File[] names = new File(dir, "gstatic").listFiles((d, n) -> n.endsWith(".name"));
    if (names == null) return 0;
    java.util.Arrays.sort(names);
    int seeded = 0;
    for (File nameFile : names) {
      if (seeded >= MAX_SEEDED) break;
      String sha256 = nameFile.getName().substring(0, nameFile.getName().length() - 5);
      if (!sha256.matches("[0-9a-f]{64}")) continue;
      String name;
      try {
        name = new String(Files.readAllBytes(nameFile.toPath()), StandardCharsets.UTF_8).trim();
      } catch (IOException e) {
        continue;
      }
      if (!NAME.matcher(name).matches()) continue;
      File font = new File(dir, "gstatic/" + sha256 + ".ttf");
      if (!font.isFile()) continue;
      if (copy(font, new File(files, name + "_" + sha256 + ".ttf")) != null) {
        handed(font, nameFamily(name));
        seeded++;
      }
    }
    return seeded;
  }

  private static File copy(File font, File target) {
    if (target.isFile() && target.length() == font.length()) return target;
    try {
      target.getParentFile().mkdirs();
      File tmp = File.createTempFile(".google-font", ".tmp", target.getParentFile());
      Files.copy(font.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
      Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
      return target;
    } catch (IOException e) {
      System.err.println("compose-preview google fonts: " + target + ": " + e);
      return null;
    }
  }

  private static File await(String key, JSONObject request, long waitMillis) {
    File dir = dir();
    if (dir == null) return null;
    File file = new File(dir, key);
    if (file.isFile()) return file;
    File missing = new File(dir, key + MISSING);
    // The host marks a font it could not find, and asks again only after a day.
    long asked = System.currentTimeMillis();
    if (missing.isFile() && asked - missing.lastModified() < DAY_MILLIS) return null;
    Protocol channel = protocol;
    if (channel == null || !channel.enabled()) return null;
    channel.event(EVENT, request);
    long deadline = System.nanoTime() + waitMillis * 1_000_000L;
    while (System.nanoTime() < deadline) {
      if (file.isFile()) return file;
      // Marked missing since it was asked for: it isn't coming.
      if (missing.isFile() && missing.lastModified() >= asked - 1_000) return null;
      try {
        Thread.sleep(100);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return null;
      }
    }
    return file.isFile() ? file : null;
  }

  // What google_fonts prints when a font fails to load: its API file name, and, from the HTTP
  // fetch, its URL, which names the file by its SHA-256.
  private static final Pattern UNABLE =
      Pattern.compile("google_fonts was unable to load font (.+?) because");
  private static final Pattern URL =
      Pattern.compile("https://fonts\\.gstatic\\.com/s/a/([0-9a-f]{64})\\.ttf");

  /**
   * As a Flutter app's engine starts ({@link FlutterHost#extractAssets}), before its Dart code
   * runs: seeds the app's files directory ({@link #seedFlutter}) and watches its log ({@link
   * #watchFlutter}). Nothing without a cache.
   */
  static void flutterStarting() {
    if (!enabled()) return;
    File files = RuntimeEnvironment.getApplication().getFilesDir();
    seedFlutter(files);
    watchFlutter(files);
  }

  /**
   * As a Flutter app's engine starts: watches its log for {@code google_fonts}' failed fetches, and puts
   * each font, from the cache, in the app's files directory under the name {@code google_fonts}
   * looks for first ({@code <family>_<variant>_<sha256>.ttf}), so its next try finds it: the
   * next time the widget that asked builds. Its next launch finds it at once ({@link
   * #seedFlutter}).
   */
  static void watchFlutter(File files) {
    if (!enabled() || watching) return;
    watching = true;
    Thread thread =
        new Thread(
            () -> {
              int cursor = 0;
              while (true) {
                try {
                  Thread.sleep(250);
                  List<ShadowLog.LogItem> logs = ShadowLog.getLogs();
                  if (logs.size() < cursor) cursor = 0;
                  for (int i = cursor; i < logs.size(); i++) {
                    place(files, String.valueOf(logs.get(i).msg));
                  }
                  cursor = logs.size();
                } catch (InterruptedException e) {
                  return;
                } catch (RuntimeException e) {
                  System.err.println("compose-preview google fonts: " + e);
                }
              }
            },
            "google-fonts-flutter");
    thread.setDaemon(true);
    thread.start();
  }

  /** Puts the font a {@code google_fonts} failure in {@code message} names into {@code files}. */
  static File place(File files, String message) {
    Matcher unable = UNABLE.matcher(message);
    Matcher url = URL.matcher(message);
    if (!unable.find() || !url.find()) return null;
    String name = cacheName(unable.group(1));
    if (name == null) return null;
    String sha256 = url.group(1);
    File font = gstatic(sha256, name, 30_000);
    if (font == null) return null;
    return copy(font, new File(files, name + "_" + sha256 + ".ttf"));
  }

  private static final String[] WEIGHTS = {
    "Thin", "ExtraLight", "Light", "Regular", "Medium", "SemiBold", "Bold", "ExtraBold", "Black"
  };

  /**
   * {@code google_fonts}' cache name for a font from its API file name: {@code Open Sans-BoldItalic}
   * is {@code Open Sans_700italic}, {@code Lato-Regular} {@code Lato_regular}, {@code Lato-Italic}
   * {@code Lato_italic}. Null for a name it would not print.
   */
  static String cacheName(String apiName) {
    int dash = apiName.lastIndexOf('-');
    if (dash <= 0) return null;
    String family = apiName.substring(0, dash);
    String part = apiName.substring(dash + 1);
    if (family.contains("/") || family.contains("..")) return null;
    boolean italic = part.endsWith("Italic");
    String weightName = italic ? part.substring(0, part.length() - "Italic".length()) : part;
    if (weightName.isEmpty()) weightName = "Regular";
    int weight = -1;
    for (int i = 0; i < WEIGHTS.length; i++) {
      if (WEIGHTS[i].equals(weightName)) weight = (i + 1) * 100;
    }
    if (weight < 0) return null;
    String variant =
        weight == 400 ? (italic ? "italic" : "regular") : weight + (italic ? "italic" : "");
    return family + "_" + variant;
  }
}
