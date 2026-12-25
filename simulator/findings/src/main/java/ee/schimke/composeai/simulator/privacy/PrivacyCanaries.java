package ee.schimke.composeai.simulator.privacy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Marked, unique fake values ("canaries") seeded into the simulated device for privacy and Data
 * Safety auditing, together with a matcher that finds them in raw and common encoded/hashed forms
 * (URL-encoded, Base64, Base64URL, SHA-256, SHA-1, MD5, normalized phone digits, and rounded
 * coordinates).
 */
public final class PrivacyCanaries {

  public static final String DEFAULT_EMAIL = "canary.user.7f3a9c@privacy.sim.invalid";
  public static final String DEFAULT_NAME = "Canary SimUser 7f3a9c";
  public static final String DEFAULT_PHONE = "+15550197392";
  public static final double DEFAULT_LATITUDE = 37.421973;
  public static final double DEFAULT_LONGITUDE = -122.084197;
  public static final String DEFAULT_CONTACT_NAME = "Canary Contact 4b8e2d";
  public static final String DEFAULT_CONTACT_EMAIL = "canary.contact.4b8e2d@privacy.sim.invalid";
  public static final String DEFAULT_CONTACT_PHONE = "+15550194821";
  public static final String DEFAULT_ANDROID_ID = "c4a9f0e1b2d37a8e";
  public static final String DEFAULT_ADVERTISING_ID = "c4a9f0e1-7f3a-4c9b-8e2d-51a6b7c8d9e0";
  public static final String DEFAULT_IMEI = "359881090147392";
  public static final String DEFAULT_CLIPBOARD = "CANARY-CLIP-9e4f2a7c";
  public static final String DEFAULT_SHARED_FILE_NAME = "canary_document_8c3d1f.txt";
  public static final String DEFAULT_SHARED_FILE_CONTENT = "CANARY-FILE-CONTENT-8c3d1f9a";

  /** One canary value and the Google Play Data Safety taxonomy it belongs to. */
  public record Canary(
      String id,
      String value,
      String dataSafetyCategory,
      String dataType,
      boolean caseInsensitive) {}

  /** One searchable representation of a {@link Canary}. */
  public record Needle(Canary canary, String encoding, String pattern, boolean caseInsensitive) {}

  /** A canary match found in an inspected string or payload. */
  public record Match(
      Canary canary, String encoding, String matchedPattern, String excerpt) {}

  public final String email;
  public final String name;
  public final String phoneNumber;
  public final double latitude;
  public final double longitude;
  public final String contactName;
  public final String contactEmail;
  public final String contactPhone;
  public final String androidId;
  public final String advertisingId;
  public final String imei;
  public final String clipboard;
  public final String sharedFileName;
  public final String sharedFileContent;

  private final List<Canary> canaries;
  private final List<Needle> needles;

  private PrivacyCanaries(
      String email,
      String name,
      String phoneNumber,
      double latitude,
      double longitude,
      String contactName,
      String contactEmail,
      String contactPhone,
      String androidId,
      String advertisingId,
      String imei,
      String clipboard,
      String sharedFileName,
      String sharedFileContent) {
    this.email = email;
    this.name = name;
    this.phoneNumber = phoneNumber;
    this.latitude = latitude;
    this.longitude = longitude;
    this.contactName = contactName;
    this.contactEmail = contactEmail;
    this.contactPhone = contactPhone;
    this.androidId = androidId;
    this.advertisingId = advertisingId;
    this.imei = imei;
    this.clipboard = clipboard;
    this.sharedFileName = sharedFileName;
    this.sharedFileContent = sharedFileContent;
    this.canaries = buildCanaries();
    this.needles = buildNeedles(this.canaries);
  }

  public static PrivacyCanaries defaults() {
    return new PrivacyCanaries(
        DEFAULT_EMAIL,
        DEFAULT_NAME,
        DEFAULT_PHONE,
        DEFAULT_LATITUDE,
        DEFAULT_LONGITUDE,
        DEFAULT_CONTACT_NAME,
        DEFAULT_CONTACT_EMAIL,
        DEFAULT_CONTACT_PHONE,
        DEFAULT_ANDROID_ID,
        DEFAULT_ADVERTISING_ID,
        DEFAULT_IMEI,
        DEFAULT_CLIPBOARD,
        DEFAULT_SHARED_FILE_NAME,
        DEFAULT_SHARED_FILE_CONTENT);
  }

  /** Creates a canary set from optional JSON overrides (e.g. a {@code --state} privacy section). */
  public static PrivacyCanaries fromJson(JSONObject config) {
    if (config == null) return defaults();
    return new PrivacyCanaries(
        nonBlank(config, "email", DEFAULT_EMAIL),
        nonBlank(config, "name", DEFAULT_NAME),
        nonBlank(config, "phoneNumber", nonBlank(config, "phone", DEFAULT_PHONE)),
        config.has("latitude") ? config.optDouble("latitude", DEFAULT_LATITUDE) : DEFAULT_LATITUDE,
        config.has("longitude")
            ? config.optDouble("longitude", DEFAULT_LONGITUDE)
            : DEFAULT_LONGITUDE,
        nonBlank(config, "contactName", DEFAULT_CONTACT_NAME),
        nonBlank(config, "contactEmail", DEFAULT_CONTACT_EMAIL),
        nonBlank(config, "contactPhone", DEFAULT_CONTACT_PHONE),
        nonBlank(config, "androidId", DEFAULT_ANDROID_ID),
        nonBlank(config, "advertisingId", DEFAULT_ADVERTISING_ID),
        nonBlank(config, "imei", DEFAULT_IMEI),
        nonBlank(config, "clipboard", DEFAULT_CLIPBOARD),
        nonBlank(config, "sharedFileName", DEFAULT_SHARED_FILE_NAME),
        nonBlank(config, "sharedFileContent", DEFAULT_SHARED_FILE_CONTENT));
  }

  private static String nonBlank(JSONObject obj, String key, String fallback) {
    if (!obj.has(key) || obj.isNull(key)) return fallback;
    String value = obj.optString(key, "");
    return value.isEmpty() ? fallback : value;
  }

  public List<Canary> all() {
    return canaries;
  }

  public List<Needle> needles() {
    return needles;
  }

  /** Scans {@code text} for any canary in raw or encoded/hashed forms (at most one match per canary). */
  public List<Match> scanText(String text) {
    if (text == null || text.isEmpty()) return Collections.emptyList();
    String lower = text.toLowerCase(Locale.ROOT);
    Map<String, Match> found = new LinkedHashMap<>();
    for (Needle needle : needles) {
      if (found.containsKey(needle.canary().id())) continue;
      int idx =
          needle.caseInsensitive()
              ? lower.indexOf(needle.pattern().toLowerCase(Locale.ROOT))
              : text.indexOf(needle.pattern());
      if (idx >= 0) {
        found.put(
            needle.canary().id(),
            new Match(
                needle.canary(),
                needle.encoding(),
                needle.pattern(),
                excerpt(text, idx, needle.pattern().length())));
      }
    }
    return found.isEmpty() ? Collections.emptyList() : new ArrayList<>(found.values());
  }

  /**
   * Scans raw {@code bytes} (decompressing gzip when {@code contentEncoding} indicates it or the
   * gzip magic header is present) as UTF-8 text.
   */
  public List<Match> scanBytes(byte[] bytes, String contentEncoding) {
    if (bytes == null || bytes.length == 0) return Collections.emptyList();
    byte[] effective = bytes;
    if (isGzip(bytes, contentEncoding)) {
      byte[] unzipped = gunzip(bytes, 2 * 1024 * 1024);
      if (unzipped != null) effective = unzipped;
    }
    String text = new String(effective, StandardCharsets.UTF_8);
    return scanText(text);
  }

  public JSONObject toJson() {
    JSONObject out = new JSONObject();
    try {
      out.put("email", email);
      out.put("name", name);
      out.put("phoneNumber", phoneNumber);
      out.put("latitude", latitude);
      out.put("longitude", longitude);
      out.put("contactName", contactName);
      out.put("contactEmail", contactEmail);
      out.put("contactPhone", contactPhone);
      out.put("androidId", androidId);
      out.put("advertisingId", advertisingId);
      out.put("imei", imei);
      out.put("clipboard", clipboard);
      out.put("sharedFileName", sharedFileName);
      out.put("sharedFileContent", sharedFileContent);
      JSONArray items = new JSONArray();
      for (Canary c : canaries) {
        JSONObject item = new JSONObject();
        item.put("id", c.id());
        item.put("value", c.value());
        item.put("dataSafetyCategory", c.dataSafetyCategory());
        item.put("dataType", c.dataType());
        items.put(item);
      }
      out.put("items", items);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return out;
  }

  private List<Canary> buildCanaries() {
    List<Canary> list = new ArrayList<>();
    list.add(new Canary("email", email, "Personal info", "Email address", true));
    list.add(new Canary("name", name, "Personal info", "Name", false));
    list.add(new Canary("phone_number", phoneNumber, "Personal info", "Phone number", false));
    list.add(
        new Canary(
            "location_lat",
            String.format(Locale.ROOT, "%.6f", latitude),
            "Location",
            "Precise location",
            false));
    list.add(
        new Canary(
            "location_lng",
            String.format(Locale.ROOT, "%.6f", longitude),
            "Location",
            "Precise location",
            false));
    list.add(new Canary("contact_name", contactName, "Contacts", "Contacts", false));
    list.add(new Canary("contact_email", contactEmail, "Contacts", "Contacts", true));
    list.add(new Canary("contact_phone", contactPhone, "Contacts", "Contacts", false));
    list.add(new Canary("android_id", androidId, "Device or other IDs", "Device or other IDs", true));
    list.add(
        new Canary(
            "advertising_id",
            advertisingId,
            "Device or other IDs",
            "Advertising ID",
            true));
    list.add(new Canary("imei", imei, "Device or other IDs", "Device or other IDs", false));
    list.add(new Canary("clipboard", clipboard, "Personal info", "Clipboard", false));
    list.add(
        new Canary(
            "shared_file",
            sharedFileContent,
            "Files and docs",
            "Files and docs",
            false));
    list.add(
        new Canary(
            "shared_file_name",
            sharedFileName,
            "Files and docs",
            "Files and docs",
            false));
    return Collections.unmodifiableList(list);
  }

  private List<Needle> buildNeedles(List<Canary> items) {
    List<Needle> out = new ArrayList<>();
    for (Canary c : items) {
      Set<String> seen = new LinkedHashSet<>();
      addNeedle(out, seen, c, "raw", c.value(), c.caseInsensitive());

      // Location rounded forms (4 and 5 decimal places, ~11m and ~1.1m precision)
      if ("location_lat".equals(c.id())) {
        addNeedle(out, seen, c, "rounded_5dp", String.format(Locale.ROOT, "%.5f", latitude), false);
        addNeedle(out, seen, c, "rounded_4dp", String.format(Locale.ROOT, "%.4f", latitude), false);
      } else if ("location_lng".equals(c.id())) {
        addNeedle(
            out, seen, c, "rounded_5dp", String.format(Locale.ROOT, "%.5f", longitude), false);
        addNeedle(
            out, seen, c, "rounded_4dp", String.format(Locale.ROOT, "%.4f", longitude), false);
      }

      // Phone number digit-only variants
      if ("phone_number".equals(c.id()) || "contact_phone".equals(c.id())) {
        String digits = c.value().replaceAll("[^0-9]", "");
        if (digits.length() >= 10) {
          addNeedle(out, seen, c, "digits", digits, false);
          if (digits.length() == 11 && digits.startsWith("1")) {
            addNeedle(out, seen, c, "national_digits", digits.substring(1), false);
          }
        }
      }

      // URL-encoded forms
      String urlPlus = URLEncoder.encode(c.value(), StandardCharsets.UTF_8);
      addNeedle(out, seen, c, "url", urlPlus, c.caseInsensitive());
      String urlPercent = urlPlus.replace("+", "%20");
      addNeedle(out, seen, c, "url", urlPercent, c.caseInsensitive());

      // Base64 and Base64URL forms (skip very short strings < 6 chars)
      if (c.value().length() >= 6) {
        byte[] rawBytes = c.value().getBytes(StandardCharsets.UTF_8);
        addNeedle(
            out, seen, c, "base64", Base64.getEncoder().encodeToString(rawBytes), false);
        addNeedle(
            out,
            seen,
            c,
            "base64_nopad",
            Base64.getEncoder().withoutPadding().encodeToString(rawBytes),
            false);
        addNeedle(
            out,
            seen,
            c,
            "base64url",
            Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes),
            false);
      }

      // Cryptographic hashes (ad SDKs commonly send SHA-256 / SHA-1 / MD5 of normalized email,
      // phone, advertising ID, or Android ID).
      if (c.value().length() >= 8) {
        String normalized = c.value().trim().toLowerCase(Locale.ROOT);
        addNeedle(out, seen, c, "sha256", hash("SHA-256", normalized), true);
        if (!normalized.equals(c.value())) {
          addNeedle(out, seen, c, "sha256", hash("SHA-256", c.value()), true);
        }
        addNeedle(out, seen, c, "sha1", hash("SHA-1", normalized), true);
        addNeedle(out, seen, c, "md5", hash("MD5", normalized), true);
      }
    }
    return Collections.unmodifiableList(out);
  }

  private static void addNeedle(
      List<Needle> out,
      Set<String> seen,
      Canary canary,
      String encoding,
      String pattern,
      boolean caseInsensitive) {
    if (pattern == null || pattern.length() < 5) return;
    String key = caseInsensitive ? pattern.toLowerCase(Locale.ROOT) : pattern;
    if (seen.add(key)) {
      out.add(new Needle(canary, encoding, pattern, caseInsensitive));
    }
  }

  public static String hash(String algorithm, String input) {
    try {
      MessageDigest md = MessageDigest.getInstance(algorithm);
      byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
      StringBuilder sb = new StringBuilder(digest.length * 2);
      for (byte b : digest) {
        sb.append(Character.forDigit((b >>> 4) & 0xf, 16));
        sb.append(Character.forDigit(b & 0xf, 16));
      }
      return sb.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String excerpt(String text, int index, int matchLen) {
    int start = Math.max(0, index - 32);
    int end = Math.min(text.length(), index + matchLen + 32);
    String slice = text.substring(start, end).replace('\n', ' ').replace('\r', ' ');
    if (start > 0) slice = "…" + slice;
    if (end < text.length()) slice = slice + "…";
    return slice;
  }

  private static boolean isGzip(byte[] bytes, String contentEncoding) {
    if (contentEncoding != null && contentEncoding.toLowerCase(Locale.ROOT).contains("gzip")) {
      return true;
    }
    return bytes.length >= 2 && bytes[0] == (byte) 0x1f && bytes[1] == (byte) 0x8b;
  }

  private static byte[] gunzip(byte[] bytes, int maxBytes) {
    try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(bytes));
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      byte[] buf = new byte[4096];
      int n;
      int total = 0;
      while ((n = in.read(buf)) >= 0) {
        int keep = Math.min(n, maxBytes - total);
        if (keep > 0) {
          out.write(buf, 0, keep);
          total += keep;
        }
        if (total >= maxBytes) break;
      }
      return out.toByteArray();
    } catch (IOException e) {
      return null;
    }
  }
}
