package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.StringReader;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/** {@link UiAutomatorDump}: the XML {@code uiautomator dump} writes. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class UiAutomatorDumpTest {

  @Test
  public void writesTheAttributesToolsRead() throws Exception {
    Hierarchy.Node root = new Hierarchy.Node();
    root.cls = "android.widget.FrameLayout";
    Hierarchy.Node box = new Hierarchy.Node();
    box.cls = "android.widget.CheckBox";
    box.text = "Fish & \"chips\" <1>\u0001\n\uD83D\uDE00";
    box.viewId = "com.example:id/box";
    box.focusable = true;
    box.flags.add("clickable");
    box.flags.add("checked");
    box.bounds.set(1, 2, 30, 40);
    root.children.add(box);

    String xml = UiAutomatorDump.xml(root, 1);
    Element hierarchy =
        DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(new InputSource(new StringReader(xml)))
            .getDocumentElement();
    assertEquals("1", hierarchy.getAttribute("rotation"));
    Element node = (Element) hierarchy.getFirstChild().getFirstChild();
    assertEquals("Fish & \"chips\" <1>.\n\uD83D\uDE00", node.getAttribute("text"));
    assertEquals("com.example:id/box", node.getAttribute("resource-id"));
    assertEquals("[1,2][30,40]", node.getAttribute("bounds"));
    assertEquals("true", node.getAttribute("checkable"));
    assertEquals("true", node.getAttribute("checked"));
    assertEquals("true", node.getAttribute("focusable"));
    assertEquals("true", node.getAttribute("enabled"));
    assertEquals("false", node.getAttribute("scrollable"));
    assertEquals("", node.getAttribute("content-desc"));
  }

  @Test
  public void anEmptyScreenIsAnEmptyHierarchy() {
    assertTrue(UiAutomatorDump.xml(null, 0).endsWith("<hierarchy rotation=\"0\"></hierarchy>"));
  }
}
