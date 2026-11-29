package ee.schimke.composeai.simulator;

import java.awt.Rectangle;
import java.awt.Window;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import org.robolectric.simulator.SimulatorPanelRegistry;

/** Where the window's Tools menu opens its inspectors. On the event thread. */
public final class ToolWindows {
  private ToolWindows() {}

  /**
   * Places a tool window, the first time it shows, to the right of the device window and of the
   * tool windows already open, kept on the screen.
   */
  public static void placeBeside(Window tool) {
    JPanel panel = SimulatorPanelRegistry.getActivePanel();
    Window device = panel == null ? null : SwingUtilities.getWindowAncestor(panel);
    if (device == null) return;
    int x = device.getX() + device.getWidth();
    for (Window other : Window.getWindows()) {
      if (other != tool && other != device && other.isShowing() && other instanceof JFrame) {
        x = Math.max(x, other.getX() + other.getWidth());
      }
    }
    Rectangle screen = device.getGraphicsConfiguration().getBounds();
    x = Math.min(x, screen.x + screen.width - tool.getWidth());
    tool.setLocation(Math.max(screen.x, x), device.getY());
  }
}
