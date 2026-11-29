package ee.schimke.composeai.simulator;

import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JToolBar;
import javax.swing.JTree;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.table.DefaultTableModel;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeCellRenderer;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreePath;

/**
 * The window's Tools → Layout Inspector: the default display's windows as the {@code hierarchy}
 * command sees them (views, and Compose semantics through their accessibility nodes), as a tree,
 * with the selected node's properties beside it and its bounds outlined on the device window. The
 * outline is on the window's glass pane, so screenshots never contain it.
 *
 * <p>Snapshots are taken on the app's main thread, as the {@code hierarchy} command takes them:
 * Refresh, or Live (once a second).
 */
public final class LayoutInspectorWindow {

  private static final int LIVE_MS = 1000;

  /** The default display's windows, top-most last; set by the session. On the main thread. */
  static volatile Supplier<List<Hierarchy.Node>> source;

  /** Where the selection is outlined; set by the session. */
  static volatile AgentOverlay overlay;

  private static LayoutInspectorWindow open;

  private final JFrame frame = new JFrame("Layout Inspector");
  private final DefaultTreeModel treeModel = new DefaultTreeModel(new DefaultMutableTreeNode("…"));
  private final JTree tree = new JTree(treeModel);
  private final DefaultTableModel properties =
      new DefaultTableModel(new Object[] {"Property", "Value"}, 0) {
        @Override
        public boolean isCellEditable(int row, int column) {
          return false;
        }
      };
  private final JLabel status = new JLabel();
  private final JCheckBox live = new JCheckBox("Live");
  private final javax.swing.JToggleButton pick = new javax.swing.JToggleButton("Pick");

  /** The last snapshot shown, which picking searches; top-most window last. */
  private List<Hierarchy.Node> windows = List.of();

  /** Picking waits for this to be shown: the snapshot taken when Pick was turned on. */
  private boolean pickAfterSnapshot;

  private final Timer liveTimer = new Timer(LIVE_MS, e -> refresh());
  private boolean pending;

  /** Shows the window, opening it the first time; on the event thread. */
  public static void show() {
    if (open == null) {
      open = new LayoutInspectorWindow();
      ee.schimke.composeai.simulator.ToolWindows.placeBeside(open.frame);
    }
    open.frame.setVisible(true);
    open.frame.toFront();
    open.refresh();
  }

  private LayoutInspectorWindow() {
    tree.setRootVisible(false);
    tree.setShowsRootHandles(true);
    tree.setCellRenderer(new Renderer());
    tree.addTreeSelectionListener(e -> selected());

    JButton refresh = new JButton("Refresh");
    refresh.addActionListener(e -> refresh());
    live.addActionListener(
        e -> {
          if (live.isSelected()) liveTimer.start();
          else liveTimer.stop();
        });
    JToolBar bar = new JToolBar();
    bar.setFloatable(false);
    bar.add(refresh);
    bar.add(live);
    pick.setToolTipText("Hover over the device window, click a node to select it (Esc cancels)");
    pick.addActionListener(e -> pick(pick.isSelected()));
    bar.add(pick);
    bar.addSeparator();
    bar.add(status);

    JSplitPane split =
        new JSplitPane(
            JSplitPane.HORIZONTAL_SPLIT,
            new JScrollPane(tree),
            new JScrollPane(new JTable(properties)));
    split.setResizeWeight(0.6);
    frame.getContentPane().add(bar, BorderLayout.NORTH);
    frame.getContentPane().add(split, BorderLayout.CENTER);
    frame.setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
    frame.addWindowListener(
        new java.awt.event.WindowAdapter() {
          @Override
          public void windowClosing(java.awt.event.WindowEvent e) {
            liveTimer.stop();
            live.setSelected(false);
            pick(false);
            outline(null);
          }
        });
    frame.setPreferredSize(new Dimension(760, 640));
    frame.pack();
  }

  /** Takes a snapshot on the main thread, then shows it here. */
  private void refresh() {
    Supplier<List<Hierarchy.Node>> from = source;
    if (from == null) {
      status.setText("no app session yet");
      return;
    }
    if (pending) return;
    pending = true;
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              List<Hierarchy.Node> windows;
              String failure = null;
              try {
                windows = from.get();
              } catch (RuntimeException e) {
                windows = List.of();
                failure = String.valueOf(e);
              }
              List<Hierarchy.Node> shown = windows;
              String why = failure;
              SwingUtilities.invokeLater(() -> show(shown, why));
            });
  }

  private void show(List<Hierarchy.Node> windows, String failure) {
    pending = false;
    this.windows = windows;
    if (pickAfterSnapshot) {
      pickAfterSnapshot = false;
      // On the event thread already: starting here leaves no queued gap for Pick to be turned
      // off in, after which a deferred start would take the window's clicks.
      beginPick();
    }
    List<String> path = selectedPath();
    DefaultMutableTreeNode root = new DefaultMutableTreeNode("windows");
    int[] count = {0};
    for (Hierarchy.Node window : windows) root.add(treeOf(window, count));
    treeModel.setRoot(root);
    for (int i = 0; i < tree.getRowCount() && i < 64; i++) tree.expandRow(i);
    reselect(root, path);
    status.setText(
        failure != null ? failure : windows.size() + " windows · " + count[0] + " nodes");
  }

  private static DefaultMutableTreeNode treeOf(Hierarchy.Node node, int[] count) {
    count[0]++;
    DefaultMutableTreeNode tree = new DefaultMutableTreeNode(node);
    for (Hierarchy.Node child : node.children) tree.add(treeOf(child, count));
    return tree;
  }

  /** The selected node's labels from the root, to find it again in the next snapshot. */
  private List<String> selectedPath() {
    TreePath selected = tree.getSelectionPath();
    List<String> labels = new ArrayList<>();
    if (selected == null) return labels;
    for (Object part : selected.getPath())
      labels.add(label(((DefaultMutableTreeNode) part).getUserObject()));
    return labels;
  }

  private void reselect(DefaultMutableTreeNode root, List<String> labels) {
    if (labels.size() < 2) return;
    DefaultMutableTreeNode at = root;
    for (int i = 1; i < labels.size(); i++) {
      DefaultMutableTreeNode next = null;
      for (int c = 0; c < at.getChildCount(); c++) {
        DefaultMutableTreeNode child = (DefaultMutableTreeNode) at.getChildAt(c);
        if (label(child.getUserObject()).equals(labels.get(i))) {
          next = child;
          break;
        }
      }
      if (next == null) break;
      at = next;
    }
    if (at != root) {
      TreePath path = new TreePath(at.getPath());
      tree.setSelectionPath(path);
      tree.scrollPathToVisible(path);
    }
  }

  private void selected() {
    properties.setRowCount(0);
    TreePath path = tree.getSelectionPath();
    Object value =
        path == null
            ? null
            : ((DefaultMutableTreeNode) path.getLastPathComponent()).getUserObject();
    if (!(value instanceof Hierarchy.Node node)) {
      outline(null);
      return;
    }
    row("class", node.cls);
    row("resourceId", node.id);
    row("text", node.text);
    row("contentDescription", node.desc);
    row("hint", node.hint);
    row("state", node.state);
    Rect b = node.bounds;
    row("bounds", "[" + b.left + "," + b.top + "][" + b.right + "," + b.bottom + "]");
    row("size", b.width() + " × " + b.height() + " px");
    row("flags", node.flags.isEmpty() ? null : String.join(", ", node.flags));
    row("children", String.valueOf(node.children.size()));
    outline(b);
  }

  /**
   * Starts or ends pick mode: the device window's pointer outlines the node under it, and a click
   * selects that node here. Picking begins once a fresh snapshot is shown, so it matches the
   * screen.
   */
  private void pick(boolean on) {
    AgentOverlay to = overlay;
    if (!on) {
      pickAfterSnapshot = false;
      if (to != null) to.pick(null);
      pick.setSelected(false);
      selected(); // the selection's outline again, in place of the hovered one
      return;
    }
    if (source == null) {
      pick.setSelected(false);
      status.setText("no app session yet");
      return;
    }
    // Picking starts once this snapshot is shown, so a pick never searches an older screen.
    pickAfterSnapshot = true;
    status.setText("taking a snapshot to pick in…");
    refresh();
  }

  /** Hands the device window's pointer to the pick, the fresh snapshot now in [windows]. */
  private void beginPick() {
    // Pick turned off, or the inspector closed, while the snapshot was on its way.
    if (!pick.isSelected() || !frame.isVisible()) return;
    AgentOverlay to = overlay;
    boolean started =
        to != null
            && to.pick(
                new AgentOverlay.PickListener() {
                  @Override
                  public void hover(int x, int y) {
                    Hierarchy.Node node = Hierarchy.nodeAt(windows, x, y);
                    outline(node == null ? null : node.bounds);
                    status.setText(node == null ? x + "," + y : label(node) + "  @ " + x + "," + y);
                  }

                  @Override
                  public void picked(int x, int y) {
                    pick.setSelected(false);
                    Hierarchy.Node node = Hierarchy.nodeAt(windows, x, y);
                    if (node != null) select(node);
                    else selected();
                    frame.toFront();
                  }

                  @Override
                  public void cancelled() {
                    pick.setSelected(false);
                    selected();
                  }
                });
    if (!started) {
      pick.setSelected(false);
      status.setText("no device window to pick in");
    }
  }

  /** Selects [node]'s row in the tree, expanding down to it. */
  private void select(Hierarchy.Node node) {
    DefaultMutableTreeNode root = (DefaultMutableTreeNode) treeModel.getRoot();
    java.util.Enumeration<javax.swing.tree.TreeNode> all = root.depthFirstEnumeration();
    while (all.hasMoreElements()) {
      DefaultMutableTreeNode row = (DefaultMutableTreeNode) all.nextElement();
      if (row.getUserObject() == node) {
        TreePath path = new TreePath(row.getPath());
        tree.setSelectionPath(path);
        tree.scrollPathToVisible(path);
        return;
      }
    }
  }

  private void row(String name, String value) {
    if (value != null) properties.addRow(new Object[] {name, value});
  }

  private static void outline(Rect bounds) {
    AgentOverlay to = overlay;
    if (to != null) to.highlight(bounds);
  }

  /** What the tree shows for a node: its class's simple name, then its id or text. */
  static String label(Object value) {
    if (!(value instanceof Hierarchy.Node node)) return String.valueOf(value);
    String cls = node.cls == null ? "?" : node.cls.substring(node.cls.lastIndexOf('.') + 1);
    StringBuilder out = new StringBuilder(cls);
    if (node.id != null) out.append("  #").append(node.id.substring(node.id.indexOf('/') + 1));
    String text = node.text != null ? node.text : node.desc;
    if (text != null) {
      String one = text.replace('\n', ' ');
      out.append("  \"").append(one.length() > 40 ? one.substring(0, 40) + "…" : one).append('"');
    }
    return out.toString();
  }

  private static final class Renderer extends DefaultTreeCellRenderer {
    @Override
    public Component getTreeCellRendererComponent(
        JTree tree, Object value, boolean sel, boolean exp, boolean leaf, int row, boolean focus) {
      Object user = ((DefaultMutableTreeNode) value).getUserObject();
      return super.getTreeCellRendererComponent(tree, label(user), sel, exp, leaf, row, focus);
    }
  }
}
