package ee.schimke.composeai.simulator;

import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import android.graphics.fonts.FontStyle;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Seeds Pixel / Wear OS system font aliases ({@code google-sans-flex}, {@code roboto-flex}) into
 * Android's {@code Typeface.sSystemFontMap} inside the Robolectric simulator sandbox.
 *
 * <p>On a real Pixel Watch / Wear OS 6+ device, {@code /system/etc/fonts.xml} registers {@code
 * google-sans-flex} (used by the Wear OS 8 global status bar and Pixel system UI) and {@code
 * roboto-flex} (used by Wear Compose Material 3's {@code TypefaceTokens.Brand}). Robolectric ships
 * only stock AOSP Roboto, so without seeding those aliases both fall back to plain Roboto.
 *
 * <p>Each family is its variable TTF from the {@code google/fonts} repository, as on a device, so
 * Paint's font variation settings reach its axes ({@code wdth}, {@code opsz}, any {@code wght}).
 * When that cannot be had, static TTFs for regular (400) and semibold (600) weights from Google
 * Fonts CSS2 stand in. Either is downloaded on demand and cached on disk under {@code composeai.fonts.cacheDir} (defaulting to {@code
 * ~/.cache/compose-ai-tools/fonts}, matching {@code compose-preview-daemon}'s {@code
 * <slug>-<weight>.ttf} naming). Offline environments or {@code -Dcomposeai.fonts.offline=true} skip
 * downloads silently and fall back to stock system fonts without failing the session.
 */
final class SystemFontAliases {

  static final String CACHE_DIR_PROPERTY = "composeai.fonts.cacheDir";
  static final String OFFLINE_PROPERTY = "composeai.fonts.offline";

  private static final int CONNECT_TIMEOUT_MS = 4_000;
  private static final int READ_TIMEOUT_MS = 8_000;
  /** How long a weight Google Fonts had no TTF for is not asked for again. */
  static final long UNAVAILABLE_FOR_MILLIS = 7L * 24 * 60 * 60 * 1000;
  private static final int[] SEEDED_WEIGHTS = {400, 600};
  private static final Pattern TTF_URL = Pattern.compile("url\\((https://[^)]+\\.ttf)\\)");

  private static final Map<String, String> ALIASES = new LinkedHashMap<>();

  static {
    ALIASES.put("google-sans-flex", "Google Sans Flex");
    ALIASES.put("roboto-flex", "Roboto Flex");
  }

  private SystemFontAliases() {}

  /**
   * Seeds {@code Typeface.sSystemFontMap} for every alias in {@link #ALIASES}. Idempotent; returns
   * the slugs now present in the map.
   */
  static List<String> seed() {
    Map<String, Typeface> map = systemFontMap();
    if (map == null) return List.of();
    return seed(map, defaultCacheDir(), isOffline());
  }

  static List<String> seed(Map<String, Typeface> map, File cacheDir, boolean offline) {
    List<String> seeded = new ArrayList<>();
    for (Map.Entry<String, String> entry : ALIASES.entrySet()) {
      String slug = entry.getKey();
      String family = entry.getValue();
      if (map.containsKey(slug)) {
        seeded.add(slug);
        continue;
      }
      Typeface tf = buildFamilyTypeface(cacheDir, slug, family, offline);
      if (tf != null) {
        map.put(slug, tf);
        seeded.add(slug);
      }
    }
    return seeded;
  }

  private static Typeface buildFamilyTypeface(
      File cacheDir, String slug, String family, boolean offline) {
    File variable = resolveVariable(cacheDir, slug, family, offline);
    if (variable != null) {
      Typeface typeface = variableTypeface(variable);
      if (typeface != null) return typeface;
    }
    FontFamily.Builder familyBuilder = null;
    File firstFile = null;
    for (int weight : SEEDED_WEIGHTS) {
      File ttf = resolveCachedOrDownload(cacheDir, slug, family, weight, offline);
      if (ttf == null || !ttf.isFile()) continue;
      if (firstFile == null) firstFile = ttf;
      try {
        Font font =
            new Font.Builder(ttf)
                .setWeight(weight)
                .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                .build();
        if (familyBuilder == null) {
          familyBuilder = new FontFamily.Builder(font);
        } else {
          familyBuilder.addFont(font);
        }
      } catch (IOException | RuntimeException ignored) {
        // Fall back to single-file Typeface below.
      }
    }
    if (familyBuilder != null) {
      try {
        return new Typeface.CustomFallbackBuilder(familyBuilder.build())
            .setStyle(new FontStyle(FontStyle.FONT_WEIGHT_NORMAL, FontStyle.FONT_SLANT_UPRIGHT))
            .build();
      } catch (RuntimeException ignored) {
        // Fall back to single-file Typeface below.
      }
    }
    if (firstFile == null) return null;
    try {
      return Typeface.createFromFile(firstFile);
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  /**
   * The family from its variable file: one font for each of {@link #SEEDED_WEIGHTS}, each the file
   * instanced at that {@code wght}, so a weight picks its face as from static files, and the axes
   * are all still there for a {@code Paint.setFontVariationSettings} ({@code wdth}, {@code opsz},
   * a {@code wght} between the seeded ones).
   */
  private static Typeface variableTypeface(File variable) {
    try {
      FontFamily.Builder familyBuilder = null;
      for (int weight : SEEDED_WEIGHTS) {
        Font font =
            new Font.Builder(variable)
                .setWeight(weight)
                .setSlant(FontStyle.FONT_SLANT_UPRIGHT)
                .setFontVariationSettings("'wght' " + weight)
                .build();
        if (familyBuilder == null) {
          familyBuilder = new FontFamily.Builder(font);
        } else {
          familyBuilder.addFont(font);
        }
      }
      return new Typeface.CustomFallbackBuilder(familyBuilder.build())
          .setStyle(new FontStyle(FontStyle.FONT_WEIGHT_NORMAL, FontStyle.FONT_SLANT_UPRIGHT))
          .build();
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  /**
   * The family's variable TTF, the one with an {@code fvar} table, cached as {@code
   * <slug>-variable.ttf}; null when there is none or it cannot be had now.
   *
   * <p>Google Fonts' CSS API never serves it: every TTF it hands out is a static instance, and for
   * a purely variable family (Roboto Flex) it has none at all for most weights. The {@code
   * google/fonts} repository holds the file the instances are built from: the family's directory
   * under one of the licence roots, whose {@code METADATA.pb} names the variable file by its axis
   * list ({@code RobotoFlex[GRAD,opsz,slnt,wdth,wght].ttf}). The same lookup as {@code
   * compose-preview-daemon}'s {@code downloadVariableFromGoogleFontsRepo}.
   */
  static File resolveVariable(File cacheDir, String slug, String family, boolean offline) {
    File cached = new File(cacheDir, slug + "-variable.ttf");
    if (cached.isFile() && cached.length() > 1024) return cached;
    if (offline) return null;
    File unavailable = new File(cacheDir, slug + "-variable.unavailable");
    if (unavailable.isFile()
        && System.currentTimeMillis() - unavailable.lastModified() < UNAVAILABLE_FOR_MILLIS) {
      return null;
    }
    try {
      String repoSlug = family.replaceAll("[^A-Za-z0-9]", "").toLowerCase(java.util.Locale.ROOT);
      for (String licence : LICENCE_DIRS) {
        String base = GOOGLE_FONTS_REPO + "/" + licence + "/" + repoSlug + "/";
        String metadata = httpGetString(base + "METADATA.pb");
        if (metadata == null || metadata.isEmpty()) continue;
        String fileName = variableFileName(metadata);
        if (fileName == null) break;
        byte[] bytes =
            httpGetBytes(base + fileName.replace("[", "%5B").replace("]", "%5D"));
        if (bytes == null || !hasFvarTable(bytes)) break;
        if (!cacheDir.isDirectory() && !cacheDir.mkdirs()) return null;
        File tmp = File.createTempFile(slug + "-variable-", ".ttf.part", cacheDir);
        try {
          java.nio.file.Files.write(tmp.toPath(), bytes);
          java.nio.file.Files.move(
              tmp.toPath(), cached.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
          tmp.delete();
        }
        return cached;
      }
      // Every licence root answered without the family, or it has no variable file.
      markUnavailable(cacheDir, unavailable);
      return null;
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  private static final String GOOGLE_FONTS_REPO =
      "https://raw.githubusercontent.com/google/fonts/main";
  private static final String[] LICENCE_DIRS = {"ofl", "apache", "ufl"};
  private static final Pattern VARIABLE_FILE =
      Pattern.compile("filename:\\s*\"([^\"]*\\[[^\"]*][^\"]*)\"");

  /** The upright variable file {@code METADATA.pb} names, or null when it names none. */
  static String variableFileName(String metadata) {
    Matcher m = VARIABLE_FILE.matcher(metadata);
    while (m.find()) {
      String name = m.group(1);
      if (!name.substring(0, name.indexOf('[')).endsWith("-Italic")) return name;
    }
    return null;
  }

  /** Whether [bytes] is an sfnt font whose table directory has an {@code fvar}: a variable font. */
  static boolean hasFvarTable(byte[] bytes) {
    if (bytes.length < 12) return false;
    int tables = ((bytes[4] & 0xFF) << 8) | (bytes[5] & 0xFF);
    if (bytes.length < 12 + tables * 16) return false;
    for (int i = 0; i < tables; i++) {
      int at = 12 + i * 16;
      if (bytes[at] == 'f' && bytes[at + 1] == 'v' && bytes[at + 2] == 'a' && bytes[at + 3] == 'r') {
        return true;
      }
    }
    return false;
  }

  static File defaultCacheDir() {
    String configured = System.getProperty(CACHE_DIR_PROPERTY);
    if (configured != null && !configured.isBlank()) {
      return new File(configured.trim());
    }
    String xdg = System.getenv("XDG_CACHE_HOME");
    File base =
        (xdg != null && !xdg.isBlank())
            ? new File(xdg)
            : new File(System.getProperty("user.home", "."), ".cache");
    return new File(new File(base, "compose-ai-tools"), "fonts");
  }

  private static boolean isOffline() {
    return "true".equalsIgnoreCase(System.getProperty(OFFLINE_PROPERTY, "").trim());
  }

  static File resolveCachedOrDownload(
      File cacheDir, String slug, String family, int weight, boolean offline) {
    File cached = new File(cacheDir, slug + "-" + weight + ".ttf");
    if (cached.isFile() && cached.length() > 1024) return cached;
    if (offline) return null;
    // Google Fonts has no static TTF for some weights (Roboto Flex at 600: an empty stylesheet).
    // Asked again on every launch, that was half a second of each one; it is asked again after
    // UNAVAILABLE_FOR_MILLIS, in case the family gains the weight.
    File unavailable = unavailableMarker(cacheDir, slug, weight);
    if (unavailable.isFile()
        && System.currentTimeMillis() - unavailable.lastModified() < UNAVAILABLE_FOR_MILLIS) {
      return null;
    }

    try {
      String ttfUrl = fetchTruetypeUrl(family, weight);
      if (ttfUrl == null) {
        markUnavailable(cacheDir, unavailable);
        return null;
      }
      if (!cacheDir.exists() && !cacheDir.mkdirs() && !cacheDir.isDirectory()) return null;
      File tmp = File.createTempFile(slug + "-" + weight + "-", ".ttf.part", cacheDir);
      try {
        download(ttfUrl, tmp);
        if (tmp.length() <= 1024) {
          tmp.delete();
          return null;
        }
        try {
          java.nio.file.Files.move(
              tmp.toPath(),
              cached.toPath(),
              java.nio.file.StandardCopyOption.ATOMIC_MOVE,
              java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
          java.nio.file.Files.move(
              tmp.toPath(),
              cached.toPath(),
              java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return cached;
      } catch (IOException | RuntimeException e) {
        tmp.delete();
        if (cached.isFile() && cached.length() > 1024) return cached;
        return null;
      }
    } catch (IOException | RuntimeException ignored) {
      return null;
    }
  }

  /** The file that says Google Fonts answered with no TTF for [slug] at [weight]. */
  static File unavailableMarker(File cacheDir, String slug, int weight) {
    return new File(cacheDir, slug + "-" + weight + ".unavailable");
  }

  private static void markUnavailable(File cacheDir, File marker) {
    try {
      if (!cacheDir.isDirectory() && !cacheDir.mkdirs()) return;
      java.nio.file.Files.write(marker.toPath(), new byte[0]);
    } catch (IOException | RuntimeException ignored) {
      // Asked again next launch.
    }
  }

  /**
   * The TTF's URL; null when Google Fonts answered and has none for [weight]. Throws when there
   * was no answer (offline, a timeout, a server error), which says nothing about the font.
   */
  private static String fetchTruetypeUrl(String family, int weight) throws IOException {
    String encoded = URLEncoder.encode(family, StandardCharsets.UTF_8);
    // Request the exact weight with a non-woff2 User-Agent so Google Fonts CSS2 serves a direct
    // .ttf URL for that weight.
    String query =
        "https://fonts.googleapis.com/css2?family=" + encoded + ":wght@" + weight + "&display=swap";
    String css = httpGetString(query);
    if (css == null) return null;
    Matcher m = TTF_URL.matcher(css);
    return m.find() ? m.group(1) : null;
  }

  private static String httpGetString(String urlString) throws IOException {
    HttpURLConnection conn = (HttpURLConnection) new URL(urlString).openConnection();
    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
    conn.setReadTimeout(READ_TIMEOUT_MS);
    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (compatible; compose-ai-tools)");
    try {
      int code = conn.getResponseCode();
      // A client error is an answer (no such family or weight); a server error, a rate limit or a
      // timeout is not, and is asked again next launch.
      if (transientStatus(code)) throw new IOException("HTTP " + code + " from " + urlString);
      if (code != 200) return "";
      try (InputStream in = conn.getInputStream()) {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
      }
    } finally {
      conn.disconnect();
    }
  }

  /** Whether HTTP [code] says nothing about the font: try again later rather than remember it. */
  static boolean transientStatus(int code) {
    return code >= 500 || code == 408 || code == 429;
  }

  /** The body; null for a client error (no such file). Throws when there was no answer. */
  private static byte[] httpGetBytes(String urlString) throws IOException {
    HttpURLConnection conn = (HttpURLConnection) new URL(urlString).openConnection();
    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
    conn.setReadTimeout(READ_TIMEOUT_MS);
    conn.setRequestProperty("User-Agent", "compose-ai-tools-fonts");
    try {
      int code = conn.getResponseCode();
      if (transientStatus(code)) throw new IOException("HTTP " + code + " from " + urlString);
      if (code != 200) return null;
      try (InputStream in = conn.getInputStream()) {
        return in.readAllBytes();
      }
    } finally {
      conn.disconnect();
    }
  }

  private static void download(String urlString, File dest) throws IOException {
    HttpURLConnection conn = (HttpURLConnection) new URL(urlString).openConnection();
    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
    conn.setReadTimeout(READ_TIMEOUT_MS);
    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (compatible; compose-ai-tools)");
    try {
      if (conn.getResponseCode() != 200) return;
      try (InputStream in = conn.getInputStream();
          FileOutputStream out = new FileOutputStream(dest)) {
        in.transferTo(out);
      }
    } finally {
      conn.disconnect();
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Typeface> systemFontMap() {
    try {
      Field field = Typeface.class.getDeclaredField("sSystemFontMap");
      field.setAccessible(true);
      Object value = field.get(null);
      return value instanceof Map ? (Map<String, Typeface>) value : null;
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }
}
