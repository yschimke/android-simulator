package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import android.content.pm.ServiceInfo;
import android.os.Bundle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/** Which of a widget service's metadata is its provider XML. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class TileHostWidgetXmlTest {

  @Test
  public void findsTheProviderByItsMetadataNameWhateverTheXmlIsCalled() {
    ServiceInfo service = new ServiceInfo();
    service.metaData = new Bundle();
    // An app's own ids, which are in no resource table here: the names are not looked at.
    service.metaData.putInt("androidx.wear.tiles.PREVIEW", 0x7f080001);
    service.metaData.putInt("androidx.glance.wear.widget.provider", 0x7f140005);
    assertEquals(0x7f140005, TileHost.widgetXml(service));
  }

  @Test
  public void aServiceWithoutOneHasNone() {
    ServiceInfo service = new ServiceInfo();
    assertEquals(0, TileHost.widgetXml(service));
    service.metaData = new Bundle();
    service.metaData.putInt("androidx.wear.tiles.PREVIEW", 0x7f080001);
    assertEquals(0, TileHost.widgetXml(service));
  }
}
