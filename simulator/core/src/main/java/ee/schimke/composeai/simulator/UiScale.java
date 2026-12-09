package ee.schimke.composeai.simulator;

import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.util.ArrayList;
import java.util.List;
import javax.swing.UIManager;
import javax.swing.plaf.FontUIResource;

/**
 * The part of the host's UI scale Java cannot apply itself. On Linux, Java's X11 toolkit takes only
 * a whole-number scale ({@code sun.java2d.uiScale} is truncated), so on a 125% or 150% desktop
 * windows draw at 100% and their menus and text come out small. The CLI works out the fraction left
 * over (the screen's scale over the whole number Java uses) and passes it to this JVM as {@link
 * #EXTRA_PROPERTY}; here it enlarges Swing's fonts and the device window's starting zoom by it.
 * 1 everywhere else, and whenever the property is unset.
 */
public final class UiScale {
  /** The extra factor, a decimal of at least 1; read by the CLI and this JVM alike. */
  public static final String EXTRA_PROPERTY = "composeai.ui.extraScale";

  private static boolean fontsScaled;

  private UiScale() {}

  /** The extra factor: 1 when unset, unparseable or out of range. */
  public static double extra() {
    return parse(System.getProperty(EXTRA_PROPERTY));
  }

  static double parse(String value) {
    if (value == null) return 1;
    try {
      double extra = Double.parseDouble(value.trim());
      return extra >= 1 && extra <= 4 ? extra : 1;
    } catch (NumberFormatException e) {
      return 1;
    }
  }

  /**
   * Multiplies the look and feel's default fonts (menus, labels, buttons) by {@link #extra()}.
   * Once per JVM; nothing headless or without an extra factor. Call before the first window.
   */
  public static synchronized void scaleSwingFonts() {
    if (fontsScaled) return;
    fontsScaled = true;
    double extra = extra();
    if (extra <= 1.001 || GraphicsEnvironment.isHeadless()) return;
    List<Object> keys = new ArrayList<>();
    for (Object key : UIManager.getLookAndFeelDefaults().keySet()) keys.add(key);
    for (Object key : keys) {
      Object value = UIManager.get(key);
      if (value instanceof FontUIResource) {
        Font font = (Font) value;
        UIManager.put(key, new FontUIResource(font.deriveFont((float) (font.getSize2D() * extra))));
      }
    }
  }
}
