package ee.schimke.composeai.chromium;

import java.util.Locale;
import java.util.Set;

/**
 * The schemes a browser loads itself, or that never leave it: {@code http(s)}, {@code about:},
 * {@code data:} and the like. A navigation to any other ({@code myapp://cb}, {@code intent:}, {@code
 * tel:}) is the device's to start, as Chrome on a phone turns it into an intent.
 */
public final class WebSchemes {

  /** The schemes the browser keeps. A URL without a scheme is a relative one, and kept too. */
  public static final Set<String> WEB =
      Set.of(
          "http",
          "https",
          "about",
          "data",
          "blob",
          "javascript",
          "file",
          "filesystem",
          "ws",
          "wss",
          "chrome",
          "chrome-error",
          "chrome-extension",
          "chrome-untrusted",
          "devtools",
          "view-source");

  /** [url]'s scheme, lower case, or "" when it has none. */
  public static String scheme(String url) {
    if (url == null) return "";
    int colon = url.indexOf(':');
    if (colon <= 0) return "";
    String scheme = url.substring(0, colon);
    for (int i = 0; i < scheme.length(); i++) {
      char c = scheme.charAt(i);
      boolean ok =
          Character.isLetter(c)
              || (i > 0 && (Character.isDigit(c) || c == '+' || c == '-' || c == '.'));
      if (!ok) return "";
    }
    return scheme.toLowerCase(Locale.ROOT);
  }

  /** Whether the browser loads [url] itself: a web scheme, or none. */
  public static boolean isWeb(String url) {
    String scheme = scheme(url);
    return scheme.isEmpty() || WEB.contains(scheme);
  }

  /** {@link #WEB} as a JavaScript regular expression on a {@code URL}'s {@code protocol}. */
  static String protocolPattern() {
    return "^(" + String.join("|", new java.util.TreeSet<>(WEB)).replace(".", "\\.") + "):$";
  }

  private WebSchemes() {}
}
