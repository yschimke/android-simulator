package ee.schimke.composeai.simulator.inspect;

import ee.schimke.composeai.simulator.net.PcapCapture;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JToggleButton;
import javax.swing.JToolBar;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.table.AbstractTableModel;
import org.json.JSONObject;

/**
 * The window's Tools → Network Inspector: the inspector's exchanges as a table (newest last), the
 * selected one's headers and bodies below, and Record, Clear and Save HAR. Opening it starts
 * recording; closing it leaves recording as it is. What it shows, credential headers included, is
 * this machine's own window: only the control channel and HAR files redact by default.
 */
public final class NetworkInspectorWindow {

  private static NetworkInspectorWindow open;

  private final JFrame frame = new JFrame("Network Inspector");
  private final Model model = new Model();
  private final JTable table = new JTable(model);
  private final JTextArea headers = text();
  private final JTextArea request = text();
  private final JTextArea response = text();
  private final JToggleButton record = new JToggleButton("Record");
  private final JToggleButton pcap = new JToggleButton("Wireshark capture…");
  private final JLabel status = new JLabel();
  private final java.util.function.Consumer<HttpExchange> listener = e -> refreshSoon();
  private final Timer refresh = new Timer(200, e -> refreshNow());

  /** Shows the window, opening it the first time; on the event thread. */
  public static void show() {
    if (open == null) {
      open = new NetworkInspectorWindow();
      ee.schimke.composeai.simulator.ToolWindows.placeBeside(open.frame);
    }
    HttpInspector.record(true);
    open.frame.setVisible(true);
    open.frame.toFront();
  }

  private NetworkInspectorWindow() {
    refresh.setRepeats(false);
    table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
    table.setAutoCreateRowSorter(true);
    table.getSelectionModel().addListSelectionListener(e -> showSelected());
    int[] widths = {40, 60, 50, 420, 70, 60};
    for (int i = 0; i < widths.length; i++) {
      table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
    }

    record.addActionListener(e -> HttpInspector.record(record.isSelected()));
    JButton clear = new JButton("Clear");
    clear.addActionListener(e -> HttpInspector.clear());
    JButton har = new JButton("Save HAR…");
    har.addActionListener(e -> saveHar());
    JToolBar bar = new JToolBar();
    bar.setFloatable(false);
    bar.add(record);
    bar.add(clear);
    bar.add(har);
    JButton netlog = new JButton("Save NetLog…");
    netlog.addActionListener(e -> saveNetLog());
    bar.add(netlog);
    pcap.addActionListener(e -> togglePcap());
    bar.add(pcap);
    bar.addSeparator();
    bar.add(status);

    JTabbedPane details = new JTabbedPane();
    details.addTab("Headers", new JScrollPane(headers));
    details.addTab("Request", new JScrollPane(request));
    details.addTab("Response", new JScrollPane(response));
    JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, new JScrollPane(table), details);
    split.setResizeWeight(0.5);

    frame.getContentPane().add(bar, BorderLayout.NORTH);
    frame.getContentPane().add(split, BorderLayout.CENTER);
    frame.setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
    frame.setPreferredSize(new Dimension(900, 640));
    frame.pack();
    HttpInspector.addListener(listener);
    refreshNow();
  }

  private static JTextArea text() {
    JTextArea area = new JTextArea();
    area.setEditable(false);
    area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
    return area;
  }

  /**
   * From OkHttp's threads: coalesced onto the event thread, at most one refresh per timer period.
   * Not restarted while pending, so steady traffic still refreshes the table.
   */
  private void refreshSoon() {
    SwingUtilities.invokeLater(
        () -> {
          if (!refresh.isRunning()) refresh.start();
        });
  }

  private void refreshNow() {
    HttpExchange selected = selected();
    model.rows = HttpInspector.exchanges();
    model.fireTableDataChanged();
    if (selected != null) {
      int row = model.rows.indexOf(selected);
      if (row >= 0) {
        int view = table.convertRowIndexToView(row);
        if (view >= 0) table.getSelectionModel().setSelectionInterval(view, view);
      }
    }
    record.setSelected(HttpInspector.recording());
    String hook = HttpInspector.hook();
    status.setText(
        model.rows.size() + " kept · " + (hook == null ? "OkHttp not loaded yet" : hook));
  }

  private HttpExchange selected() {
    int view = table.getSelectedRow();
    if (view < 0) return null;
    int row = table.convertRowIndexToModel(view);
    return row < model.rows.size() ? model.rows.get(row) : null;
  }

  private void showSelected() {
    HttpExchange e = selected();
    if (e == null) {
      headers.setText("");
      request.setText("");
      response.setText("");
      return;
    }
    StringBuilder h = new StringBuilder();
    h.append(e.method).append(' ').append(e.url).append('\n');
    if (e.code() != 0)
      h.append(e.protocol())
          .append(' ')
          .append(e.code())
          .append(' ')
          .append(e.message())
          .append('\n');
    if (e.error() != null) h.append("error: ").append(e.error()).append('\n');
    h.append(
        String.format(Locale.ROOT, "wait %.1f ms, total %.1f ms%n%n", e.waitMs(), e.totalMs()));
    h.append("Request headers\n");
    for (HttpExchange.Header header : e.requestHeaders) {
      h.append("  ").append(header.name()).append(": ").append(header.value()).append('\n');
    }
    h.append("\nResponse headers\n");
    for (HttpExchange.Header header : e.responseHeaders()) {
      h.append("  ").append(header.name()).append(": ").append(header.value()).append('\n');
    }
    headers.setText(h.toString());
    headers.setCaretPosition(0);
    request.setText(
        bodyText(
            HttpInspector.body(e.requestBody, e.requestContentType, null, e.requestBodyOmitted)));
    request.setCaretPosition(0);
    response.setText(
        bodyText(
            HttpInspector.body(
                e.responseBody(),
                e.responseContentType(),
                e.responseHeader("Content-Encoding"),
                e.responseTruncated()
                    ? "truncated at " + HttpInspector.MAX_BODY + " bytes"
                    : null)));
    response.setCaretPosition(0);
  }

  private static String bodyText(JSONObject body) {
    StringBuilder out = new StringBuilder();
    if (!body.isNull("note")) out.append("(").append(body.optString("note")).append(")\n");
    if (body.has("encoding")) out.append("(base64)\n");
    if (body.has("contentEncoding"))
      out.append("(still ").append(body.optString("contentEncoding")).append(")\n");
    String text = body.optString("text", "");
    out.append(text.startsWith("{") || text.startsWith("[") ? pretty(text) : text);
    return out.toString();
  }

  private static String pretty(String json) {
    try {
      return json.startsWith("{")
          ? new JSONObject(json).toString(2)
          : new org.json.JSONArray(json).toString(2);
    } catch (org.json.JSONException e) {
      return json;
    }
  }

  /** Starts a Wireshark capture to a file the person picks, or ends the one running. */
  private void togglePcap() {
    if (Boolean.TRUE.equals(PcapCapture.state().get("capturing"))) {
      java.util.Map<String, Object> done = PcapCapture.stop();
      pcap.setSelected(false);
      JOptionPane.showMessageDialog(
          frame,
          done.get("packets")
              + " packets over "
              + done.get("connections")
              + " connections in\n"
              + done.get("path"),
          "Wireshark capture",
          JOptionPane.INFORMATION_MESSAGE);
      return;
    }
    JFileChooser chooser = new JFileChooser();
    chooser.setSelectedFile(new File("simulator.pcapng"));
    if (chooser.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) {
      pcap.setSelected(false);
      return;
    }
    PcapCapture.start(chooser.getSelectedFile());
    pcap.setSelected(true);
  }

  private void saveNetLog() {
    JFileChooser chooser = new JFileChooser();
    chooser.setSelectedFile(new File("netlog.json"));
    if (chooser.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return;
    try {
      HttpInspector.writeNetLog(chooser.getSelectedFile(), HttpInspector.exchanges(), true);
    } catch (IOException | RuntimeException ex) {
      JOptionPane.showMessageDialog(
          frame, String.valueOf(ex), "Save NetLog", JOptionPane.ERROR_MESSAGE);
    }
  }

  private void saveHar() {
    JFileChooser chooser = new JFileChooser();
    chooser.setSelectedFile(new File("network.har"));
    if (chooser.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return;
    int redact =
        JOptionPane.showConfirmDialog(
            frame,
            "Redact Authorization and cookie headers?",
            "Save HAR",
            JOptionPane.YES_NO_CANCEL_OPTION);
    if (redact == JOptionPane.CANCEL_OPTION || redact == JOptionPane.CLOSED_OPTION) return;
    try {
      HttpInspector.writeHar(
          chooser.getSelectedFile(), HttpInspector.exchanges(), redact == JOptionPane.YES_OPTION);
    } catch (IOException | RuntimeException ex) {
      JOptionPane.showMessageDialog(
          frame, String.valueOf(ex), "Save HAR", JOptionPane.ERROR_MESSAGE);
    }
  }

  private static final class Model extends AbstractTableModel {
    private static final String[] COLUMNS = {"#", "Method", "Status", "URL", "Size", "ms"};
    List<HttpExchange> rows = new ArrayList<>();

    @Override
    public int getRowCount() {
      return rows.size();
    }

    @Override
    public int getColumnCount() {
      return COLUMNS.length;
    }

    @Override
    public String getColumnName(int column) {
      return COLUMNS[column];
    }

    @Override
    public Class<?> getColumnClass(int column) {
      return column == 0 || column == 4 ? Long.class : String.class;
    }

    @Override
    public Object getValueAt(int row, int column) {
      HttpExchange e = rows.get(row);
      return switch (column) {
        case 0 -> e.id;
        case 1 -> e.method;
        case 2 -> e.error() != null ? "failed" : e.code() == 0 ? "…" : String.valueOf(e.code());
        case 3 -> e.url;
        case 4 -> e.responseBytes();
        default -> e.totalMs() < 0 ? "…" : String.format(Locale.ROOT, "%.0f", e.totalMs());
      };
    }
  }
}
