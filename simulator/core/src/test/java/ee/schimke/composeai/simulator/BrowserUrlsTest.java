package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.BrowserUrls.Kind;
import java.io.File;
import java.util.List;
import org.junit.Test;

/** Which URLs the device browser keeps, and which it hands to the device. */
public class BrowserUrlsTest {

  @Test
  public void theWebStaysInTheBrowser() {
    assertEquals(Kind.WEB, BrowserUrls.kind("http://10.0.2.2:8123/auth/authorize"));
    assertEquals(Kind.WEB, BrowserUrls.kind("HTTPS://example.com/"));
    assertEquals(Kind.WEB, BrowserUrls.kind("about:blank"));
    assertEquals(Kind.WEB, BrowserUrls.kind("data:text/html,hi"));
    assertEquals(Kind.WEB, BrowserUrls.kind("blob:https://example.com/1"));
    assertEquals(Kind.WEB, BrowserUrls.kind("javascript:void(0)"));
    assertEquals(Kind.WEB, BrowserUrls.kind("/relative"));
  }

  @Test
  public void anAppsSchemeIsAViewIntent() {
    assertEquals(Kind.VIEW, BrowserUrls.kind("rcha://auth-callback?code=abc&state=xyz"));
    assertEquals(Kind.VIEW, BrowserUrls.kind("myapp://cb?x=1"));
    assertEquals(Kind.VIEW, BrowserUrls.kind("com.example.app:/oauth2redirect"));
    assertEquals(Kind.VIEW, BrowserUrls.kind("tel:+15551234"));
    assertEquals("com.example.app", BrowserUrls.scheme("com.example.app:/oauth2redirect"));
  }

  @Test
  public void anIntentUrlIsParsedAsAnIntent() {
    assertEquals(Kind.INTENT, BrowserUrls.kind("intent://cb#Intent;scheme=myapp;end"));
  }

  @Test
  public void onlyHttpOpensTheBrowser() {
    assertTrue(BrowserUrls.opens("https://example.com"));
    assertFalse(BrowserUrls.opens("about:blank"));
    assertFalse(BrowserUrls.opens("myapp://cb"));
  }

  @Test
  public void anIntentUrlsFallbackIsDecoded() {
    assertEquals(
        "https://example.com/get?app=1",
        BrowserUrls.fallbackUrl(
            "intent://cb#Intent;scheme=myapp;"
                + "S.browser_fallback_url=https%3A%2F%2Fexample.com%2Fget%3Fapp%3D1;end"));
    assertNull(BrowserUrls.fallbackUrl("intent://cb#Intent;scheme=myapp;end"));
  }

  @Test
  public void chromiumMapsTheEmulatorsHostAlias() {
    List<String> command =
        Chromium.commandLine(new File("/usr/bin/chromium"), new File("/tmp/profile"), false);
    assertFalse(command.contains("--no-sandbox"));
    assertTrue(
        Chromium.commandLine(new File("/usr/bin/chromium"), new File("/tmp/profile"), true)
            .contains("--no-sandbox"));
    assertTrue(command.contains("--host-resolver-rules=MAP 10.0.2.2 127.0.0.1"));
    assertTrue(command.contains("--headless=new"));
    assertTrue(command.contains("--remote-debugging-port=0"));
    assertTrue(command.contains("--user-data-dir=/tmp/profile"));
  }

  @Test
  public void chromiumRunsWithoutItsSandboxWhereItCannotStart() {
    assertTrue("root", Chromium.sandboxUnavailable("root", null));
    // GitHub's Ubuntu runners: AppArmor restricts unprivileged user namespaces.
    assertTrue("restricted", Chromium.sandboxUnavailable("runner", "1\n"));
    assertFalse(Chromium.sandboxUnavailable("runner", "0\n"));
    assertFalse(Chromium.sandboxUnavailable("runner", null));
  }

  @Test
  public void theUserAgentIsAPhonesChromeOfTheSameVersion() {
    assertEquals("158.0.8127.36", Chromium.chromeVersion("Chrome/158.0.8127.36"));
    assertEquals("158.0.8127.36", Chromium.chromeVersion("HeadlessChrome/158.0.8127.36"));
  }

  @Test
  public void keysThatAreNotTextKeepTheirDomNames() {
    // android.view.KeyEvent's constants, inlined at compile time.
    assertEquals("Enter", BrowserKeys.of(66).key);
    assertEquals(8, BrowserKeys.of(67).windowsCode);
    assertEquals("Tab", BrowserKeys.of(61).code);
    assertNull("a letter is typed as text", BrowserKeys.of(29));
    assertEquals("selectAll", BrowserKeys.command(29));
    assertEquals("a", BrowserKeys.letter(29));
    assertEquals('A', BrowserKeys.windowsLetter(29));
  }
}
