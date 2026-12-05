package ee.schimke.composeai.simulator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * A stable structural fingerprint of the visible UI hierarchy.
 *
 * <p>Captures window structure, view/node classes, resource ids (without applicationId prefix), and
 * structural roles while masking text, descriptions, bounds, and repeated list item counts so
 * dynamic content (clocks, counters, feed lengths) does not make the same screen look new.
 */
final class ScreenFingerprint {

  private static final Set<String> STRUCTURAL_FLAGS =
      Set.of("clickable", "longClickable", "scrollable", "editable", "checked", "unchecked", "selected", "password");

  private ScreenFingerprint() {}

  /** 16-hex-char SHA-256 prefix for [windows], or empty string when nothing is on screen. */
  static String of(List<Hierarchy.Node> windows) {
    if (windows == null || windows.isEmpty()) return "";
    StringBuilder sb = new StringBuilder();
    for (Hierarchy.Node window : windows) {
      sb.append(hashNode(window)).append('\n');
    }
    return sha256Hex(sb.toString()).substring(0, 16);
  }

  private static String hashNode(Hierarchy.Node node) {
    StringBuilder sb = new StringBuilder();
    sb.append(node.cls == null ? "" : node.cls);
    sb.append('|');
    if (node.id != null) {
      int sep = node.id.indexOf(":id/");
      sb.append(sep >= 0 ? node.id.substring(sep + 4) : node.id);
    }
    sb.append('|');
    if (!node.flags.isEmpty()) {
      List<String> flags = new ArrayList<>();
      for (String flag : node.flags) {
        if (STRUCTURAL_FLAGS.contains(flag)) flags.add(flag);
      }
      Collections.sort(flags);
      for (int i = 0; i < flags.size(); i++) {
        if (i > 0) sb.append(',');
        sb.append(flags.get(i));
      }
    }
    sb.append('[');
    String prevChild = null;
    boolean first = true;
    for (Hierarchy.Node child : node.children) {
      String h = hashNode(child);
      if (h.equals(prevChild)) continue;
      prevChild = h;
      if (!first) sb.append(',');
      first = false;
      sb.append(h);
    }
    sb.append(']');
    return sha256Hex(sb.toString()).substring(0, 16);
  }

  private static String sha256Hex(String input) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(digest.length * 2);
      for (byte b : digest) {
        hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
        hex.append(Character.forDigit(b & 0xF, 16));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
