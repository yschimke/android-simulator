package ee.schimke.composeai.simulator;

import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * On-the-fly Android pseudolocales ({@code en-XA} accented/expanded and {@code ar-XB} bidi/RTL)
 * without needing {@code pseudoLocalesEnabled} at build time or rewriting {@code resources.arsc}.
 *
 * <p>Called by {@code SimulatorShadowResources} and {@link
 * ee.schimke.composeai.simulator.shadows.SimulatorShadowTypedArray} whenever the active {@link
 * Resources} configuration is {@code en-XA} or {@code ar-XB}.
 */
public final class Pseudolocales {

  public enum Mode {
    NONE,
    ACCENTED,
    BIDI
  }

  private static final String RLM = "\u200F";
  private static final String RLO = "\u202E";
  private static final String PDF = "\u202C";

  /** AOSP {@code aapt2} expansion words appended to {@code en-XA} strings. */
  private static final String[] EXPANSION_WORDS = {
    "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven",
    "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen",
    "twenty"
  };

  /** Tokens left untouched by pseudolocalization: printf, MessageFormat, HTML tags/entities, newlines. */
  private static final Pattern PRESERVED =
      Pattern.compile(
          "%%"
              + "|%(?:[0-9]+\\$)?[-#+ 0,(<]*(?:[0-9]+)?(?:\\.[0-9]+)?(?:[tT][a-zA-Z]|[a-zA-Z])"
              + "|\\{[a-zA-Z0-9_]+\\}"
              + "|<[^>]+>"
              + "|&[a-zA-Z#0-9]+;"
              + "|[\\r\\n\\t]+");

  /** Java class names stored in string resources (e.g. CoordinatorLayout {@code layout_behavior}). */
  private static final Pattern JAVA_FQCN =
      Pattern.compile("[a-z][a-z0-9_]*(\\.[a-zA-Z0-9_$]+){2,}");

  private static final Pattern URL = Pattern.compile("https?://\\S+|android\\.resource://\\S+");

  private Pseudolocales() {}

  /** Returns the pseudolocale mode for [locale], or {@link Mode#NONE}. */
  public static Mode mode(Locale locale) {
    if (locale == null) return Mode.NONE;
    String lang = locale.getLanguage();
    String country = locale.getCountry();
    if ("en".equalsIgnoreCase(lang) && "XA".equalsIgnoreCase(country)) return Mode.ACCENTED;
    if ("ar".equalsIgnoreCase(lang) && "XB".equalsIgnoreCase(country)) return Mode.BIDI;
    return Mode.NONE;
  }

  /** Returns the pseudolocale mode for a BCP-47 / Android locale tag (e.g. {@code en-XA}). */
  public static Mode mode(String localeTag) {
    if (localeTag == null || localeTag.isEmpty()) return Mode.NONE;
    String normalized = localeTag.replace('_', '-');
    if (normalized.equalsIgnoreCase("en-XA") || normalized.equalsIgnoreCase("en-rXA")) {
      return Mode.ACCENTED;
    }
    if (normalized.equalsIgnoreCase("ar-XB") || normalized.equalsIgnoreCase("ar-rXB")) {
      return Mode.BIDI;
    }
    return Mode.NONE;
  }

  /** Returns the active pseudolocale mode for [resources], or {@link Mode#NONE}. */
  @SuppressWarnings("deprecation")
  public static Mode mode(Resources resources) {
    if (resources == null) return Mode.NONE;
    Configuration config = resources.getConfiguration();
    if (config == null) return Mode.NONE;
    Locale locale = null;
    if (Build.VERSION.SDK_INT >= 24 && !config.getLocales().isEmpty()) {
      locale = config.getLocales().get(0);
    }
    if (locale == null) locale = config.locale;
    return mode(locale);
  }

  /** Whether [resId] belongs to an app or library package rather than {@code android.R}. */
  public static boolean isAppResource(int resId) {
    int pkg = resId >>> 24;
    return pkg != 0 && pkg != 0x01;
  }

  /** Whether [text] already appears pseudolocalized in [mode]. */
  public static boolean isPseudolocalized(String text, Mode mode) {
    if (text == null || text.isEmpty()) return false;
    switch (mode) {
      case ACCENTED:
        return text.length() >= 3 && text.charAt(0) == '[' && text.charAt(text.length() - 1) == ']';
      case BIDI:
        return text.indexOf('\u202E') >= 0;
      default:
        return false;
    }
  }

  /** Transforms [input] into [mode], preserving spans when [input] is a {@link Spanned}. */
  public static CharSequence transform(CharSequence input, Mode mode) {
    if (input == null || mode == Mode.NONE) return input;
    if (!(input instanceof Spanned)) return transform(input.toString(), mode);
    String raw = input.toString();
    if (shouldSkip(raw, mode)) return input;
    if (mode == Mode.ACCENTED) {
      SpannableStringBuilder out = new SpannableStringBuilder(input);
      // Accent text runs in-place so existing spans keep their exact ranges.
      Matcher m = PRESERVED.matcher(raw);
      int pos = 0;
      int translatableChars = 0;
      while (m.find()) {
        translatableChars += accentRange(out, pos, m.start());
        pos = m.end();
      }
      translatableChars += accentRange(out, pos, raw.length());
      if (translatableChars == 0) return input;
      out.insert(0, "[");
      out.append(expansionSuffix(translatableChars)).append(']');
      return out;
    }
    // BIDI: wrap plain text runs while keeping spans.
    return transform(raw, mode);
  }

  /** Transforms [input] into [mode] ({@code en-XA} accented/expanded or {@code ar-XB} bidi). */
  public static String transform(String input, Mode mode) {
    if (input == null || mode == Mode.NONE) return input;
    if (shouldSkip(input, mode)) return input;
    return mode == Mode.ACCENTED ? toAccented(input) : toBidi(input);
  }

  private static boolean shouldSkip(String s, Mode mode) {
    if (s.isEmpty() || isPseudolocalized(s, mode)) return true;
    String trimmed = s.trim();
    if (trimmed.isEmpty()) return true;
    if (JAVA_FQCN.matcher(trimmed).matches()) return true;
    if (URL.matcher(trimmed).matches()) return true;
    return false;
  }

  private static String toAccented(String input) {
    StringBuilder out = new StringBuilder(input.length() + 16);
    out.append('[');
    Matcher m = PRESERVED.matcher(input);
    int pos = 0;
    int translatableChars = 0;
    while (m.find()) {
      translatableChars += appendAccented(out, input, pos, m.start());
      out.append(input, m.start(), m.end());
      pos = m.end();
    }
    translatableChars += appendAccented(out, input, pos, input.length());
    if (translatableChars == 0) return input;
    out.append(expansionSuffix(translatableChars));
    out.append(']');
    return out.toString();
  }

  private static String toBidi(String input) {
    StringBuilder out = new StringBuilder(input.length() + 16);
    Matcher m = PRESERVED.matcher(input);
    int pos = 0;
    boolean changed = false;
    while (m.find()) {
      changed |= appendBidiRun(out, input.substring(pos, m.start()));
      out.append(input, m.start(), m.end());
      pos = m.end();
    }
    changed |= appendBidiRun(out, input.substring(pos));
    return changed ? out.toString() : input;
  }

  private static boolean appendBidiRun(StringBuilder out, String segment) {
    if (segment.isEmpty()) return false;
    boolean hasLetter = false;
    for (int i = 0; i < segment.length(); i++) {
      if (Character.isLetter(segment.charAt(i))) {
        hasLetter = true;
        break;
      }
    }
    if (!hasLetter) {
      out.append(segment);
      return false;
    }
    // Wrap word-by-word (matching AOSP PseudoMethodBidi) so spaces and punctuation behave cleanly.
    int i = 0;
    int n = segment.length();
    while (i < n) {
      while (i < n && Character.isWhitespace(segment.charAt(i))) {
        out.append(segment.charAt(i++));
      }
      int start = i;
      while (i < n && !Character.isWhitespace(segment.charAt(i))) {
        i++;
      }
      if (i > start) {
        out.append(RLM).append(RLO).append(segment, start, i).append(PDF).append(RLM);
      }
    }
    return true;
  }

  private static int appendAccented(StringBuilder out, String src, int start, int end) {
    int letters = 0;
    for (int i = start; i < end; i++) {
      char c = src.charAt(i);
      char mapped = accent(c);
      if (mapped != 0) {
        out.append(mapped);
        letters++;
      } else {
        out.append(c);
        if (Character.isLetter(c)) letters++;
      }
    }
    return letters;
  }

  private static int accentRange(SpannableStringBuilder out, int start, int end) {
    int letters = 0;
    for (int i = start; i < end; i++) {
      char c = out.charAt(i);
      char mapped = accent(c);
      if (mapped != 0) {
        out.replace(i, i + 1, String.valueOf(mapped));
        letters++;
      } else if (Character.isLetter(c)) {
        letters++;
      }
    }
    return letters;
  }

  /** ~35–40% length expansion using AOSP's numbered expansion words. */
  private static String expansionSuffix(int translatableChars) {
    int targetChars = Math.max(4, (int) Math.ceil(translatableChars * 0.35));
    StringBuilder suffix = new StringBuilder();
    int added = 0;
    int idx = 0;
    while (added < targetChars) {
      String word = EXPANSION_WORDS[idx % EXPANSION_WORDS.length];
      suffix.append(' ').append(word);
      added += word.length() + 1;
      idx++;
    }
    return suffix.toString();
  }

  private static char accent(char c) {
    switch (c) {
      case 'a': return '\u00E5'; // å
      case 'b': return '\u0180'; // ƀ
      case 'c': return '\u00E7'; // ç
      case 'd': return '\u00F0'; // ð
      case 'e': return '\u00E9'; // é
      case 'f': return '\u0192'; // ƒ
      case 'g': return '\u011D'; // ĝ
      case 'h': return '\u0125'; // ĥ
      case 'i': return '\u00EE'; // î
      case 'j': return '\u0135'; // ĵ
      case 'k': return '\u0137'; // ķ
      case 'l': return '\u013C'; // ļ
      case 'm': return '\u0271'; // ɱ
      case 'n': return '\u00F1'; // ñ
      case 'o': return '\u00F6'; // ö
      case 'p': return '\u00FE'; // þ
      case 'q': return '\u01EB'; // ǫ
      case 'r': return '\u0155'; // ŕ
      case 's': return '\u0161'; // š
      case 't': return '\u0163'; // ţ
      case 'u': return '\u00FB'; // û
      case 'v': return '\u1E7D'; // ṽ
      case 'w': return '\u0175'; // ŵ
      case 'x': return '\u1E8B'; // ẋ
      case 'y': return '\u00FD'; // ý
      case 'z': return '\u017E'; // ž
      case 'A': return '\u00C5'; // Å
      case 'B': return '\u0181'; // Ɓ
      case 'C': return '\u00C7'; // Ç
      case 'D': return '\u00D0'; // Ð
      case 'E': return '\u00C9'; // É
      case 'F': return '\u0191'; // Ƒ
      case 'G': return '\u011C'; // Ĝ
      case 'H': return '\u0124'; // Ĥ
      case 'I': return '\u00CE'; // Î
      case 'J': return '\u0134'; // Ĵ
      case 'K': return '\u0136'; // Ķ
      case 'L': return '\u013B'; // Ļ
      case 'M': return '\u2C6E'; // Ɱ
      case 'N': return '\u00D1'; // Ñ
      case 'O': return '\u00D6'; // Ö
      case 'P': return '\u00DE'; // Þ
      case 'Q': return '\u01EA'; // Ǫ
      case 'R': return '\u0154'; // Ŕ
      case 'S': return '\u0160'; // Š
      case 'T': return '\u0162'; // Ţ
      case 'U': return '\u00DB'; // Û
      case 'V': return '\u1E7C'; // Ṽ
      case 'W': return '\u0174'; // Ŵ
      case 'X': return '\u1E8A'; // Ẋ
      case 'Y': return '\u00DD'; // Ý
      case 'Z': return '\u017D'; // Ž
      default: return 0;
    }
  }
}
