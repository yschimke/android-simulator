package ee.schimke.composeai.simulator;

import java.util.Locale;

/**
 * Which URLs the device's browser ({@link DeviceBrowser}) loads itself and which it hands to the
 * device: {@code http(s)} and the page-internal schemes stay in the browser; anything else — an
 * app's own scheme ({@code myapp://callback}), {@code intent:}, {@code tel:}, {@code mailto:} — is
 * an Android {@code VIEW} intent, as Chrome on a phone makes it. Android-free.
 */
final class BrowserUrls {

  /** How a URL leaves the page. */
  enum Kind {
    /** Loaded in the browser: {@code http}, {@code https}, and the page's own schemes. */
    WEB,
    /** {@code intent:…#Intent;…;end}: parsed with {@code Intent.parseUri(URI_INTENT_SCHEME)}. */
    INTENT,
    /** Any other scheme: {@code VIEW} of the URL, category {@code BROWSABLE}. */
    VIEW
  }

  /** [url]'s scheme, lower case, or "" when it has none. */
  static String scheme(String url) {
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

  static Kind kind(String url) {
    switch (scheme(url)) {
      case "http":
      case "https":
      case "about":
      case "data":
      case "blob":
      case "javascript":
      case "chrome-error":
      case "devtools":
      case "":
        return Kind.WEB;
      case "intent":
        return Kind.INTENT;
      default:
        return Kind.VIEW;
    }
  }

  static boolean isWeb(String url) {
    return kind(url) == Kind.WEB;
  }

  /** Whether the browser opens [url] when an app views it: {@code http} and {@code https}. */
  static boolean opens(String url) {
    String scheme = scheme(url);
    return scheme.equals("http") || scheme.equals("https");
  }

  /**
   * The {@code S.browser_fallback_url} of an {@code intent:} URL, which Chrome loads when no app
   * takes the intent; null when it has none.
   */
  static String fallbackUrl(String intentUrl) {
    int hash = intentUrl.indexOf("#Intent;");
    if (hash < 0) return null;
    for (String part : intentUrl.substring(hash + "#Intent;".length()).split(";")) {
      if (part.startsWith("S.browser_fallback_url=")) {
        String value = part.substring("S.browser_fallback_url=".length());
        try {
          return java.net.URLDecoder.decode(value, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
          return value;
        }
      }
    }
    return null;
  }

  private BrowserUrls() {}
}
