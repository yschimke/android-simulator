package ee.schimke.composeai.chromium;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The guard's reports from the events Chromium sends, against a scripted endpoint ({@link
 * FakeDevTools}): one report per navigation, however many events see it.
 */
public class ExternalNavigationsTest {

  private static final String SESSION = "page";
  private static final String APP_LINK = "myapp://cb?x=1";

  private final List<String> commands = new CopyOnWriteArrayList<>();
  private final BlockingQueue<String> reported = new LinkedBlockingQueue<>();
  private FakeDevTools browser;
  private Cdp cdp;

  @Before
  public void start() throws Exception {
    browser =
        new FakeDevTools(
            (browser, command) -> {
              commands.add(command.getString("method"));
              browser.send(
                  new JSONObject().put("id", command.getInt("id")).put("result", new JSONObject()));
            });
    cdp = Cdp.connect(browser.url());
    ExternalNavigations.install(cdp, SESSION, reported::add);
  }

  @After
  public void stop() throws Exception {
    cdp.close();
    browser.close();
  }

  private void event(String method, JSONObject params) throws Exception {
    browser.send(new JSONObject().put("method", method).put("params", params).put("sessionId", SESSION));
  }

  private void guardReports(String url) throws Exception {
    event(
        "Runtime.bindingCalled",
        new JSONObject().put("name", ExternalNavigations.BINDING).put("payload", url));
  }

  private void documentRequest(String url) throws Exception {
    event(
        "Network.requestWillBeSent",
        new JSONObject().put("type", "Document").put("request", new JSONObject().put("url", url)));
  }

  private void redirectPaused(String location) throws Exception {
    event(
        "Fetch.requestPaused",
        new JSONObject()
            .put("requestId", "interception-job-1.0")
            .put("responseStatusCode", 302)
            .put(
                "responseHeaders",
                new JSONArray().put(new JSONObject().put("name", "Location").put("value", location))));
  }

  /** The next report, or null if none comes soon. */
  private String next() throws InterruptedException {
    return reported.poll(2, TimeUnit.SECONDS);
  }

  @Test
  public void anotherSourceSeeingTheSameNavigationIsNotASecondReport() throws Exception {
    guardReports(APP_LINK);
    event("Page.frameRequestedNavigation", new JSONObject().put("url", APP_LINK));
    assertEquals(APP_LINK, next());
    assertNull(next());
  }

  @Test
  public void theSameLinkFollowedAgainIsReportedAgain() throws Exception {
    guardReports(APP_LINK);
    guardReports(APP_LINK);
    assertEquals(APP_LINK, next());
    assertEquals(APP_LINK, next());
  }

  @Test
  public void aRedirectToTheURLALinkReachedIsANewNavigation() throws Exception {
    // A link to the app the device refused, then a page whose server redirects to the same URL:
    // the redirect is failed in Chromium, so it must reach the device too.
    guardReports(APP_LINK);
    assertEquals(APP_LINK, next());
    documentRequest("http://10.0.2.2:8123/redirect");
    redirectPaused(APP_LINK);
    assertEquals(APP_LINK, next());
    for (int i = 0; i < 50 && !commands.contains("Fetch.failRequest"); i++) Thread.sleep(20);
    assertTrue(commands.toString(), commands.contains("Fetch.failRequest"));
  }
}
