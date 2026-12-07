package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;

import ee.schimke.composeai.simulator.net.NetworkGate;
import java.util.Collections;
import java.util.Map;
import org.junit.After;
import org.junit.Test;

public class ProxyRelayTest {

  @After
  public void reset() {
    NetworkGate.configureLan(true, Collections.emptyMap());
  }

  @Test
  public void aMappedHomeNameReachesTheHostProxyByItsAddress() {
    NetworkGate.configureLan(true, Map.of("homeassistant.local", "10.0.2.2"));
    assertEquals(
        "CONNECT 10.0.2.2:8123 HTTP/1.1\r\n",
        ProxyRelay.rewriteRequestLine("CONNECT homeassistant.local:8123 HTTP/1.1\r\n"));
    assertEquals(
        "GET http://10.0.2.2:8123/api/ HTTP/1.1\r\n",
        ProxyRelay.rewriteRequestLine("GET http://homeassistant.local:8123/api/ HTTP/1.1\r\n"));
    assertEquals(
        "GET http://example.com/ HTTP/1.1\r\n",
        ProxyRelay.rewriteRequestLine("GET http://example.com/ HTTP/1.1\r\n"));
  }

  @Test
  public void offTheHomeNetworkNothingIsRewritten() {
    NetworkGate.configureLan(false, Map.of("homeassistant.local", "10.0.2.2"));
    assertEquals(
        "CONNECT homeassistant.local:8123 HTTP/1.1\r\n",
        ProxyRelay.rewriteRequestLine("CONNECT homeassistant.local:8123 HTTP/1.1\r\n"));
  }
}
