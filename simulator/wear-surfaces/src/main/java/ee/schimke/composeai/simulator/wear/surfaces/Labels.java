package ee.schimke.composeai.simulator.wear.surfaces;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Labels a person can tell apart: a choice's options and the panels' lines. */
final class Labels {
  /** How long an option or a status line may be before it is clipped. */
  static final int MAX = 60;

  private Labels() {}

  /** [labels], each clipped and made unique by a " (2)", " (3)" … suffix, in order. */
  static List<String> distinct(List<String> labels) {
    List<String> out = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (String label : labels) {
      String base = clip(label == null || label.trim().isEmpty() ? "?" : label.trim());
      String unique = base;
      for (int n = 2; !seen.add(unique); n++) unique = base + " (" + n + ")";
      out.add(unique);
    }
    return out;
  }

  /** {@code pkg/.data.Source} or {@code pkg/pkg.Source} as {@code Source}. */
  static String simpleName(String component) {
    int cut = Math.max(component.lastIndexOf('/'), component.lastIndexOf('.'));
    return cut >= 0 && cut < component.length() - 1 ? component.substring(cut + 1) : component;
  }

  static String clip(String line) {
    return line.length() <= MAX ? line : line.substring(0, MAX - 3) + "...";
  }
}
