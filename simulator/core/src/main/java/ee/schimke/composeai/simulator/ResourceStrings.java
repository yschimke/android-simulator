package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Extracts string, plural, and string-array resources across all locales from an APK's {@code
 * resources.arsc}. Used by {@link LocalizationAudit} to detect missing translations and hard-coded
 * strings on screen.
 */
final class ResourceStrings {

  private static final int RES_STRING_POOL_TYPE = 0x0001;
  private static final int RES_TABLE_TYPE = 0x0002;
  private static final int RES_TABLE_PACKAGE_TYPE = 0x0200;
  private static final int RES_TABLE_TYPE_TYPE = 0x0201;

  private static final int UTF8_FLAG = 1 << 8;
  private static final int ENTRY_FLAG_COMPLEX = 0x0001;
  private static final int TYPE_STRING = 0x03;
  private static final int NO_ENTRY = 0xFFFFFFFF;

  private static final Pattern FORMAT_SPEC =
      Pattern.compile(
          "%%|%(?:[0-9]+\\$)?[-#+ 0,(<]*(?:[0-9]+)?(?:\\.[0-9]+)?(?:[tT][a-zA-Z]|[a-zA-Z])");

  static final ResourceStrings EMPTY =
      new ResourceStrings(
          Collections.emptyMap(), Collections.emptyMap(), Collections.emptySet(), false);

  /** Default-locale value -> resource name (e.g. {@code "Settings" -> "settings_title"}). */
  private final Map<String, String> defaultNameByValue;

  /** Locale tag (lowercase, e.g. {@code "de"}, {@code "de-de"}) -> resource names defined in it. */
  private final Map<String, Set<String>> translatedNamesByLocale;

  /** Every string value across every locale in the table. */
  private final Set<String> allValues;

  /** Compiled regexes for format-string resources (containing {@code %s}, {@code %d}, etc.). */
  private final List<Pattern> formatPatterns;

  private final boolean loaded;

  ResourceStrings(
      Map<String, String> defaultNameByValue,
      Map<String, Set<String>> translatedNamesByLocale,
      Set<String> allValues,
      boolean loaded) {
    this.defaultNameByValue = defaultNameByValue;
    this.translatedNamesByLocale = translatedNamesByLocale;
    this.allValues = allValues;
    this.loaded = loaded;
    this.formatPatterns = compileFormatPatterns(allValues);
  }

  boolean isLoaded() {
    return loaded;
  }

  int resourceCount() {
    return allValues.size();
  }

  /** Returns the resource name whose default-locale value equals [text], or null. */
  String defaultResourceFor(String text) {
    return defaultNameByValue.get(text);
  }

  /** Whether [resourceName] has an explicit entry for [localeTag] or its language prefix. */
  boolean hasTranslation(String resourceName, String localeTag) {
    if (localeTag == null || localeTag.isEmpty()) return true;
    String normalized = localeTag.replace('_', '-').toLowerCase(Locale.ROOT);
    Set<String> exact = translatedNamesByLocale.get(normalized);
    if (exact != null && exact.contains(resourceName)) return true;
    int dash = normalized.indexOf('-');
    if (dash > 0) {
      Set<String> lang = translatedNamesByLocale.get(normalized.substring(0, dash));
      if (lang != null && lang.contains(resourceName)) return true;
    }
    return false;
  }

  /** Whether [text] matches any string resource value (exact or printf-formatted) in any locale. */
  boolean matchesAnyResource(String text) {
    if (allValues.contains(text)) return true;
    String trimmed = text.trim();
    if (!trimmed.equals(text) && allValues.contains(trimmed)) return true;
    for (Pattern p : formatPatterns) {
      if (p.matcher(text).matches()) return true;
    }
    return false;
  }

  /** Loads string resources from [apk]'s {@code resources.arsc}, or {@link #EMPTY} on failure. */
  static ResourceStrings fromApk(File apk) {
    if (apk == null || !apk.isFile()) return EMPTY;
    try (ZipFile zip = new ZipFile(apk)) {
      ZipEntry entry = zip.getEntry("resources.arsc");
      if (entry == null) return EMPTY;
      try (InputStream in = zip.getInputStream(entry)) {
        return parse(in.readAllBytes());
      }
    } catch (IOException | RuntimeException e) {
      return EMPTY;
    }
  }

  /** Parses an Android {@code resources.arsc} byte array. */
  static ResourceStrings parse(byte[] bytes) {
    if (bytes == null || bytes.length < 12) return EMPTY;
    ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    int type = buf.getShort(0) & 0xFFFF;
    if (type != RES_TABLE_TYPE) return EMPTY;
    int headerSize = buf.getShort(2) & 0xFFFF;
    int totalSize = Math.min(buf.getInt(4), bytes.length);

    List<String> globalStrings = Collections.emptyList();
    Map<String, String> defaultNameByValue = new LinkedHashMap<>();
    Map<String, Set<String>> translatedNamesByLocale = new HashMap<>();
    Set<String> allValues = new LinkedHashSet<>();

    int offset = headerSize;
    while (offset + 8 <= totalSize) {
      int chunkType = buf.getShort(offset) & 0xFFFF;
      int chunkHeaderSize = buf.getShort(offset + 2) & 0xFFFF;
      int chunkSize = buf.getInt(offset + 4);
      if (chunkSize < 8 || offset + chunkSize > totalSize) break;
      if (chunkType == RES_STRING_POOL_TYPE) {
        globalStrings = readStringPool(buf, offset, chunkSize);
      } else if (chunkType == RES_TABLE_PACKAGE_TYPE) {
        parsePackage(
            buf,
            offset,
            chunkHeaderSize,
            chunkSize,
            globalStrings,
            defaultNameByValue,
            translatedNamesByLocale,
            allValues);
      }
      offset += chunkSize;
    }
    return new ResourceStrings(defaultNameByValue, translatedNamesByLocale, allValues, true);
  }

  private static void parsePackage(
      ByteBuffer buf,
      int pkgOffset,
      int pkgHeaderSize,
      int pkgSize,
      List<String> globalStrings,
      Map<String, String> defaultNameByValue,
      Map<String, Set<String>> translatedNamesByLocale,
      Set<String> allValues) {
    if (pkgHeaderSize < 288 || pkgOffset + pkgHeaderSize > buf.limit()) return;
    int typeStringsRel = buf.getInt(pkgOffset + 268);
    int keyStringsRel = buf.getInt(pkgOffset + 276);
    int pkgEnd = pkgOffset + pkgSize;

    List<String> typeStrings =
        typeStringsRel > 0 && pkgOffset + typeStringsRel + 8 <= pkgEnd
            ? readStringPool(buf, pkgOffset + typeStringsRel, pkgEnd - (pkgOffset + typeStringsRel))
            : Collections.emptyList();
    List<String> keyStrings =
        keyStringsRel > 0 && pkgOffset + keyStringsRel + 8 <= pkgEnd
            ? readStringPool(buf, pkgOffset + keyStringsRel, pkgEnd - (pkgOffset + keyStringsRel))
            : Collections.emptyList();

    int offset = pkgOffset + pkgHeaderSize;
    while (offset + 8 <= pkgEnd) {
      int chunkType = buf.getShort(offset) & 0xFFFF;
      int chunkHeaderSize = buf.getShort(offset + 2) & 0xFFFF;
      int chunkSize = buf.getInt(offset + 4);
      if (chunkSize < 8 || offset + chunkSize > pkgEnd) break;
      if (chunkType == RES_TABLE_TYPE_TYPE) {
        parseTypeChunk(
            buf,
            offset,
            chunkHeaderSize,
            chunkSize,
            typeStrings,
            keyStrings,
            globalStrings,
            defaultNameByValue,
            translatedNamesByLocale,
            allValues);
      }
      offset += chunkSize;
    }
  }

  private static void parseTypeChunk(
      ByteBuffer buf,
      int offset,
      int headerSize,
      int chunkSize,
      List<String> typeStrings,
      List<String> keyStrings,
      List<String> globalStrings,
      Map<String, String> defaultNameByValue,
      Map<String, Set<String>> translatedNamesByLocale,
      Set<String> allValues) {
    if (headerSize < 24 || offset + headerSize > buf.limit()) return;
    int typeId = buf.get(offset + 8) & 0xFF;
    if (typeId <= 0 || typeId > typeStrings.size()) return;
    String typeName = typeStrings.get(typeId - 1);
    if (!"string".equals(typeName) && !"plurals".equals(typeName) && !"array".equals(typeName)) {
      return;
    }
    int flags = buf.get(offset + 9) & 0xFF;
    boolean sparse = (flags & 0x01) != 0;
    boolean offset16 = (flags & 0x02) != 0;
    int entryCount = buf.getInt(offset + 12);
    int entriesStart = buf.getInt(offset + 16);
    String localeTag = readConfigLocale(buf, offset + 20, headerSize - 20);

    int offsetsStart = offset + headerSize;
    int dataStart = offset + entriesStart;
    int chunkEnd = offset + chunkSize;
    if (dataStart > chunkEnd || entryCount < 0) return;

    for (int i = 0; i < entryCount; i++) {
      int entryOffset;
      if (sparse) {
        int pos = offsetsStart + i * 4;
        if (pos + 4 > dataStart) break;
        entryOffset = (buf.getShort(pos + 2) & 0xFFFF) * 4;
      } else if (offset16) {
        int pos = offsetsStart + i * 2;
        if (pos + 2 > dataStart) break;
        int raw = buf.getShort(pos) & 0xFFFF;
        if (raw == 0xFFFF) continue;
        entryOffset = raw * 4;
      } else {
        int pos = offsetsStart + i * 4;
        if (pos + 4 > dataStart) break;
        entryOffset = buf.getInt(pos);
        if (entryOffset == NO_ENTRY) continue;
      }
      int entryPos = dataStart + entryOffset;
      if (entryPos + 8 > chunkEnd) continue;
      int entrySize = buf.getShort(entryPos) & 0xFFFF;
      int entryFlags = buf.getShort(entryPos + 2) & 0xFFFF;
      int keyIndex = buf.getInt(entryPos + 4);
      String name =
          keyIndex >= 0 && keyIndex < keyStrings.size() ? keyStrings.get(keyIndex) : null;

      if ((entryFlags & ENTRY_FLAG_COMPLEX) == 0) {
        int valuePos = entryPos + entrySize;
        if (valuePos + 8 > chunkEnd) continue;
        int dataType = buf.get(valuePos + 3) & 0xFF;
        int data = buf.getInt(valuePos + 4);
        if (dataType == TYPE_STRING && data >= 0 && data < globalStrings.size()) {
          recordString(
              globalStrings.get(data),
              name,
              localeTag,
              defaultNameByValue,
              translatedNamesByLocale,
              allValues);
        }
      } else {
        // Complex bag (plurals / string-array): ResTable_map_entry header + count ResTable_map items.
        if (entryPos + 16 > chunkEnd) continue;
        int mapCount = buf.getInt(entryPos + 12);
        int itemPos = entryPos + entrySize;
        for (int m = 0; m < mapCount && itemPos + 12 <= chunkEnd; m++) {
          int dataType = buf.get(itemPos + 7) & 0xFF;
          int data = buf.getInt(itemPos + 8);
          if (dataType == TYPE_STRING && data >= 0 && data < globalStrings.size()) {
            recordString(
                globalStrings.get(data),
                name,
                localeTag,
                defaultNameByValue,
                translatedNamesByLocale,
                allValues);
          }
          itemPos += 12;
        }
      }
    }
  }

  private static void recordString(
      String value,
      String name,
      String localeTag,
      Map<String, String> defaultNameByValue,
      Map<String, Set<String>> translatedNamesByLocale,
      Set<String> allValues) {
    if (value == null || value.isEmpty()) return;
    allValues.add(value);
    if (name == null) return;
    if (localeTag.isEmpty()) {
      defaultNameByValue.putIfAbsent(value, name);
    } else {
      translatedNamesByLocale.computeIfAbsent(localeTag, k -> new HashSet<>()).add(name);
    }
  }

  /** Reads language and country from {@code ResTable_config}, returning lowercase tag or {@code ""}. */
  private static String readConfigLocale(ByteBuffer buf, int configOffset, int maxLen) {
    if (maxLen < 12 || configOffset + 12 > buf.limit()) return "";
    String lang = unpackLocaleCode(buf.get(configOffset + 8), buf.get(configOffset + 9), 'a');
    if (lang.isEmpty()) return "";
    String country = unpackLocaleCode(buf.get(configOffset + 10), buf.get(configOffset + 11), '0');
    if (country.isEmpty()) return lang.toLowerCase(Locale.ROOT);
    return (lang + "-" + country).toLowerCase(Locale.ROOT);
  }

  private static String unpackLocaleCode(byte b0, byte b1, char base) {
    if (b0 == 0 && b1 == 0) return "";
    if ((b0 & 0x80) != 0) {
      int first = b1 & 0x1F;
      int second = ((b1 & 0xE0) >>> 5) | ((b0 & 0x03) << 3);
      int third = (b0 & 0x7C) >>> 2;
      return new String(new char[] {(char) (base + first), (char) (base + second), (char) (base + third)});
    }
    StringBuilder sb = new StringBuilder(2);
    if (b0 != 0) sb.append((char) (b0 & 0xFF));
    if (b1 != 0) sb.append((char) (b1 & 0xFF));
    return sb.toString();
  }

  private static List<String> readStringPool(ByteBuffer buf, int chunkOffset, int maxLen) {
    if (maxLen < 28 || chunkOffset + 28 > buf.limit()) return Collections.emptyList();
    int chunkType = buf.getShort(chunkOffset) & 0xFFFF;
    if (chunkType != RES_STRING_POOL_TYPE) return Collections.emptyList();
    int headerSize = buf.getShort(chunkOffset + 2) & 0xFFFF;
    int chunkSize = Math.min(buf.getInt(chunkOffset + 4), maxLen);
    int stringCount = buf.getInt(chunkOffset + 8);
    int flags = buf.getInt(chunkOffset + 16);
    int stringsStart = buf.getInt(chunkOffset + 20);
    boolean utf8 = (flags & UTF8_FLAG) != 0;

    int offsetsBase = chunkOffset + headerSize;
    int dataBase = chunkOffset + stringsStart;
    int chunkEnd = chunkOffset + chunkSize;
    if (stringCount <= 0 || dataBase > chunkEnd) return Collections.emptyList();

    List<String> out = new ArrayList<>(stringCount);
    for (int i = 0; i < stringCount; i++) {
      int offsetPos = offsetsBase + i * 4;
      if (offsetPos + 4 > dataBase) break;
      int strPos = dataBase + buf.getInt(offsetPos);
      if (strPos < dataBase || strPos >= chunkEnd) {
        out.add("");
        continue;
      }
      out.add(utf8 ? readUtf8(buf, strPos, chunkEnd) : readUtf16(buf, strPos, chunkEnd));
    }
    return out;
  }

  private static String readUtf8(ByteBuffer buf, int pos, int limit) {
    int p = pos;
    // Skip UTF-16 character length (1 or 2 bytes).
    if (p >= limit) return "";
    if ((buf.get(p) & 0x80) != 0) p += 2;
    else p += 1;
    if (p >= limit) return "";
    // Read UTF-8 byte length (1 or 2 bytes).
    int byteLen;
    int first = buf.get(p++) & 0xFF;
    if ((first & 0x80) != 0) {
      if (p >= limit) return "";
      byteLen = ((first & 0x7F) << 8) | (buf.get(p++) & 0xFF);
    } else {
      byteLen = first;
    }
    int len = Math.min(byteLen, Math.max(0, limit - p));
    byte[] raw = new byte[len];
    for (int i = 0; i < len; i++) raw[i] = buf.get(p + i);
    return new String(raw, StandardCharsets.UTF_8);
  }

  private static String readUtf16(ByteBuffer buf, int pos, int limit) {
    int p = pos;
    if (p + 2 > limit) return "";
    int charLen = buf.getShort(p) & 0xFFFF;
    p += 2;
    if ((charLen & 0x8000) != 0) {
      if (p + 2 > limit) return "";
      charLen = ((charLen & 0x7FFF) << 16) | (buf.getShort(p) & 0xFFFF);
      p += 2;
    }
    int availableChars = Math.max(0, (limit - p) / 2);
    int len = Math.min(charLen, availableChars);
    char[] chars = new char[len];
    for (int i = 0; i < len; i++) chars[i] = buf.getChar(p + i * 2);
    return new String(chars);
  }

  private static List<Pattern> compileFormatPatterns(Set<String> values) {
    List<Pattern> patterns = new ArrayList<>();
    for (String v : values) {
      if (v.indexOf('%') < 0) continue;
      Matcher m = FORMAT_SPEC.matcher(v);
      StringBuilder regex = new StringBuilder();
      int pos = 0;
      boolean hasPlaceholder = false;
      while (m.find()) {
        regex.append(Pattern.quote(v.substring(pos, m.start())));
        if ("%%".equals(m.group())) {
          regex.append(Pattern.quote("%"));
        } else {
          regex.append(".+");
          hasPlaceholder = true;
        }
        pos = m.end();
      }
      if (!hasPlaceholder) continue;
      regex.append(Pattern.quote(v.substring(pos)));
      try {
        patterns.add(Pattern.compile(regex.toString(), Pattern.DOTALL));
      } catch (RuntimeException ignored) {
        // Ignore malformed patterns.
      }
    }
    return patterns;
  }
}
