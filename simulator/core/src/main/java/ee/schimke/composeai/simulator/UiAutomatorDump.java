package ee.schimke.composeai.simulator;

/**
 * The active window as the XML a device's {@code uiautomator dump} writes, which tools parse:
 * nested {@code <node>} elements with the platform's attributes ({@code
 * AccessibilityNodeInfoDumper}).
 */
final class UiAutomatorDump {

  private UiAutomatorDump() {}

  /** [window]'s nodes on a display turned by [rotation] ({@code Surface.ROTATION_*}). */
  static String xml(Hierarchy.Node window, int rotation) {
    StringBuilder out = new StringBuilder();
    out.append("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>");
    out.append("<hierarchy rotation=\"").append(rotation).append("\">");
    if (window != null) node(window, 0, out);
    return out.append("</hierarchy>").toString();
  }

  private static void node(Hierarchy.Node node, int index, StringBuilder out) {
    boolean checked = node.has("checked");
    out.append("<node");
    attribute("index", String.valueOf(index), out);
    attribute("text", node.text, out);
    attribute("resource-id", node.viewId, out);
    attribute("class", node.cls, out);
    attribute("package", node.packageName, out);
    attribute("content-desc", node.desc, out);
    attribute("checkable", checked || node.has("unchecked"), out);
    attribute("checked", checked, out);
    attribute("clickable", node.has("clickable"), out);
    attribute("enabled", !node.has("disabled"), out);
    attribute("focusable", node.focusable, out);
    attribute("focused", node.has("focused"), out);
    attribute("scrollable", node.has("scrollable"), out);
    attribute("long-clickable", node.has("longClickable"), out);
    attribute("password", node.has("password"), out);
    attribute("selected", node.has("selected"), out);
    attribute("bounds", node.bounds.toShortString(), out);
    attribute("hint", node.hint, out);
    if (node.children.isEmpty()) {
      out.append(" />");
      return;
    }
    out.append(">");
    for (int i = 0; i < node.children.size(); i++) node(node.children.get(i), i, out);
    out.append("</node>");
  }

  private static void attribute(String name, boolean value, StringBuilder out) {
    attribute(name, String.valueOf(value), out);
  }

  private static void attribute(String name, String value, StringBuilder out) {
    out.append(' ').append(name).append("=\"");
    if (value != null) escape(value, out);
    out.append('"');
  }

  /** What XML 1.0 cannot hold becomes a dot, as the platform's dumper writes it. */
  private static void escape(String value, StringBuilder out) {
    value
        .codePoints()
        .forEach(
            c -> {
              switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\t', '\n', '\r' -> out.append("&#").append(c).append(';');
                default -> {
                  boolean valid =
                      (c >= 0x20 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD) || c >= 0x10000;
                  if (valid) out.appendCodePoint(c);
                  else out.append('.');
                }
              }
            });
  }
}
