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
  public void plainHttpToAMappedHomeNameTunnelsToItsAddressAndKeepsItsHost() {
    NetworkGate.configureLan(true, Map.of("homeassistant.local", "10.0.2.2"));
    String line = "GET http://homeassistant.local:8123/api/?a=1 HTTP/1.1\r\n";
    assertEquals("10.0.2.2:8123", ProxyRelay.tunnelTarget(line));
    assertEquals("10.0.2.2:80", ProxyRelay.tunnelTarget("GET http://homeassistant.local/ HTTP/1.1\r\n"));
    assertEquals("GET /api/?a=1 HTTP/1.1\r\n", ProxyRelay.originForm(line));
    assertEquals("GET / HTTP/1.1\r\n", ProxyRelay.originForm("GET http://homeassistant.local HTTP/1.1\r\n"));
    assertEquals(null, ProxyRelay.tunnelTarget("CONNECT homeassistant.local:443 HTTP/1.1\r\n"));
    assertEquals(null, ProxyRelay.tunnelTarget("GET http://example.com/ HTTP/1.1\r\n"));
  }

  @Test
  public void aRequestLineNamesItsHost() {
    assertEquals("homeassistant.local", ProxyRelay.targetHost("CONNECT homeassistant.local:443 HTTP/1.1\r\n"));
    assertEquals("example.com", ProxyRelay.targetHost("GET http://example.com/a HTTP/1.1\r\n"));
    assertEquals(null, ProxyRelay.targetHost("garbage"));
  }

  @Test
  public void leavingTheHomeNetworkTellsTheRelay() {
    NetworkGate.configureLan(true, Collections.emptyMap());
    java.util.concurrent.atomic.AtomicInteger lost = new java.util.concurrent.atomic.AtomicInteger();
    NetworkGate.onLanLost(lost::incrementAndGet);
    NetworkGate.configureLan(true, Collections.emptyMap());
    assertEquals(0, lost.get());
    NetworkGate.configureLan(false, Collections.emptyMap());
    assertEquals(1, lost.get());
  }

  @Test
  public void offTheHomeNetworkNothingIsRewritten() {
    NetworkGate.configureLan(false, Map.of("homeassistant.local", "10.0.2.2"));
    assertEquals(
        "CONNECT homeassistant.local:8123 HTTP/1.1\r\n",
        ProxyRelay.rewriteRequestLine("CONNECT homeassistant.local:8123 HTTP/1.1\r\n"));
  }
}
