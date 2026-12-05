package ee.schimke.composeai.simulator;

import android.app.Application;
import android.content.res.Configuration;
import android.os.Build;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Audits a live screen ({@link Hierarchy.Node} windows) for localization defects:
 *
 * <ul>
 *   <li><b>Overflows</b>: ellipsized, clipped, visually overflowing, or overlapping text nodes.
 *   <li><b>Missing translations</b>: in a non-default locale, text on screen that equals a
 *       default-locale string resource value with no translation in the active locale.
 *   <li><b>Hard-coded strings</b>: visible text on screen that matches no string resource in any
 *       locale (or is not pseudolocalized when {@code en-XA}/{@code ar-XB} is active).
 * </ul>
 */
final class LocalizationAudit {

  /** Common Android framework UI strings (from {@code android.R.string}) that aren't in the app's ARSC. */
  private static final Set<String> SYSTEM_STRINGS =
      Set.of("OK", "Cancel", "Yes", "No", "Navigate up", "More options", "Back");

  private LocalizationAudit() {}

  /** Plain-JVM representation of one text node on screen (no Android types). */
  static final class Item {
    final String text;
    final String id;
    final int left;
    final int top;
    final int right;
    final int bottom;
    final List<String> flags;

    Item(String text, String id, int left, int top, int right, int bottom, List<String> flags) {
      this.text = text;
      this.id = id;
      this.left = left;
      this.top = top;
      this.right = right;
      this.bottom = bottom;
      this.flags = flags == null ? Collections.emptyList() : flags;
    }
  }

  /** Runs a localization audit against the running [app] and its current [windows]. */
  static JSONObject audit(
      Application app, List<Hierarchy.Node> windows, ResourceStrings catalog, Set<String> allowList) {
    Locale locale = activeLocale(app);
    List<Hierarchy.Node> nodes = new ArrayList<>();
    for (Hierarchy.Node w : windows) collect(w, nodes);
    List<Item> items = new ArrayList<>(nodes.size());
    for (Hierarchy.Node n : nodes) {
      items.add(
          new Item(
              n.text,
              n.id,
              n.bounds.left,
              n.bounds.top,
              n.bounds.right,
              n.bounds.bottom,
              n.flags));
    }
    return auditItems(items, locale, catalog, allowList);
  }

  /** Pure data audit: testable on a plain JVM without Android runtime state. */
  static JSONObject auditItems(
      List<Item> items, Locale locale, ResourceStrings catalog, Set<String> allowList) {
    Set<String> allowed = allowList == null ? Collections.emptySet() : allowList;
    String localeTag = formatLocaleTag(locale);
    Pseudolocales.Mode pseudoMode = Pseudolocales.mode(locale);
    boolean isPseudo = pseudoMode != Pseudolocales.Mode.NONE;
    boolean checkMissing =
        !isPseudo
            && catalog != null
            && catalog.isLoaded()
            && locale != null
            && !locale.getLanguage().isEmpty()
            && !"en".equalsIgnoreCase(locale.getLanguage());

    JSONArray overflows = new JSONArray();
    JSONArray missingTranslations = new JSONArray();
    JSONArray hardCodedStrings = new JSONArray();
    Set<String> seenOverflow = new HashSet<>();
    Set<String> seenMissing = new HashSet<>();
    Set<String> seenHardCoded = new HashSet<>();

    for (Item n : items) {
      if (n.id != null && n.id.startsWith("sim:id/")) continue;
      if (n.text == null || n.text.isEmpty()) continue;

      List<String> overflowFlags = overflowFlags(n.flags);
      if (!overflowFlags.isEmpty()
          && seenOverflow.add(n.text + "|" + n.left + "," + n.top + "," + n.right + "," + n.bottom)) {
        overflows.put(
            new Protocol.Json()
                .put("text", n.text)
                .put("flags", new JSONArray(overflowFlags))
                .put("bounds", boundsArray(n))
                .object());
      }

      if (isNonTranslatable(n.text) || allowed.contains(n.text) || SYSTEM_STRINGS.contains(n.text)) {
        continue;
      }

      if (isPseudo) {
        if (!Pseudolocales.isPseudolocalized(n.text, pseudoMode) && seenHardCoded.add(n.text)) {
          hardCodedStrings.put(
              new Protocol.Json()
                  .put("text", n.text)
                  .put("bounds", boundsArray(n))
                  .object());
        }
        continue;
      }

      if (checkMissing) {
        String defaultRes = catalog.defaultResourceFor(n.text);
        if (defaultRes != null && !catalog.hasTranslation(defaultRes, localeTag)) {
          if (seenMissing.add(n.text)) {
            missingTranslations.put(
                new Protocol.Json()
                    .put("text", n.text)
                    .put("resource", defaultRes)
                    .put("bounds", boundsArray(n))
                    .object());
          }
          continue;
        }
      }

      if (catalog != null && catalog.isLoaded() && !catalog.matchesAnyResource(n.text)) {
        if (seenHardCoded.add(n.text)) {
          hardCodedStrings.put(
              new Protocol.Json()
                  .put("text", n.text)
                  .put("bounds", boundsArray(n))
                  .object());
        }
      }
    }

    return new Protocol.Json()
        .put("locale", localeTag)
        .put("pseudolocale", isPseudo)
        .put("resourceCount", catalog == null ? 0 : catalog.resourceCount())
        .put("overflows", overflows)
        .put("missingTranslations", missingTranslations)
        .put("hardCodedStrings", hardCodedStrings)
        .object();
  }

  /** Resolves the running app's APK file to load its {@code resources.arsc}. */
  static File apkFile(Application app) {
    String prop = System.getProperty(PackageSignatures.APK_PROPERTY);
    if (prop != null && !prop.isEmpty()) {
      File f = new File(prop);
      if (f.isFile()) return f;
    }
    if (app != null && app.getApplicationInfo() != null && app.getApplicationInfo().sourceDir != null) {
      File f = new File(app.getApplicationInfo().sourceDir);
      if (f.isFile()) return f;
    }
    return null;
  }

  static List<String> overflowFlags(List<String> flags) {
    List<String> out = new ArrayList<>();
    for (String flag : flags) {
      if ("textOverflow".equals(flag)
          || "ellipsized".equals(flag)
          || "clipped".equals(flag)
          || "overflowWidth".equals(flag)
          || "overflowHeight".equals(flag)
          || "textOverlap".equals(flag)) {
        out.add(flag);
      }
    }
    return out;
  }

  /** Strings that carry no translatable prose: numbers, times, single symbols, URLs. */
  static boolean isNonTranslatable(String text) {
    String trimmed = text.trim();
    if (trimmed.length() <= 1) return true;
    boolean hasLetter = false;
    for (int i = 0; i < trimmed.length(); i++) {
      if (Character.isLetter(trimmed.charAt(i))) {
        hasLetter = true;
        break;
      }
    }
    if (!hasLetter) return true;
    if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return true;
    return false;
  }

  private static void collect(Hierarchy.Node node, List<Hierarchy.Node> into) {
    into.add(node);
    for (Hierarchy.Node child : node.children) collect(child, into);
  }

  private static JSONArray boundsArray(Item n) {
    return new JSONArray().put(n.left).put(n.top).put(n.right).put(n.bottom);
  }

  @SuppressWarnings("deprecation")
  private static Locale activeLocale(Application app) {
    if (app == null || app.getResources() == null) return Locale.getDefault();
    Configuration cfg = app.getResources().getConfiguration();
    if (cfg == null) return Locale.getDefault();
    if (Build.VERSION.SDK_INT >= 24 && !cfg.getLocales().isEmpty()) {
      return cfg.getLocales().get(0);
    }
    return cfg.locale != null ? cfg.locale : Locale.getDefault();
  }

  private static String formatLocaleTag(Locale locale) {
    if (locale == null) return "";
    String lang = locale.getLanguage();
    String country = locale.getCountry();
    if (country == null || country.isEmpty()) return lang;
    return lang + "-" + country;
  }
}
