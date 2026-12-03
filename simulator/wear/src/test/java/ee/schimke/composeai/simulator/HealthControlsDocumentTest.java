package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.plugin.ControlPanel;
import org.junit.Test;

/** Health Services' panel ships its own document, captured when this module was built. */
public class HealthControlsDocumentTest {
  @Test
  public void shipsItsPanelDocument() {
    byte[] document = new HealthControls().document();
    assertNotNull("simulator-panels/whs.rc is on the classpath", document);
    assertTrue(document.length > 100);
  }

  @Test
  public void aPanelWithoutOneGetsNull() {
    assertNull(ControlPanel.bundledDocument(HealthControls.class, "no-such-panel"));
  }
}
