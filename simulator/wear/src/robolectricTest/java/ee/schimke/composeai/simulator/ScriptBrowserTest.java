package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** {@code --browser script}'s answers, and the system browser a browser picker inspects. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class ScriptBrowserTest {

  @Test
  public void anAnswerIsStartedAsABrowserStartsALink() {
    Intent link = ScriptBrowser.linkIntent("rcha://auth-callback?code=abc&state=xyz");

    assertEquals(Intent.ACTION_VIEW, link.getAction());
    assertEquals("rcha://auth-callback?code=abc&state=xyz", link.getDataString());
    assertTrue(link.hasCategory(Intent.CATEGORY_BROWSABLE));
    assertTrue((link.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
    assertNull(link.getComponent());
  }

  @Test
  public void anIntentUrlIsParsedWithoutItsComponent() {
    Intent link =
        ScriptBrowser.linkIntent(
            "intent://cb?x=1#Intent;scheme=myapp;package=com.example.app;"
                + "component=com.example.app/.Hidden;end");

    assertEquals("myapp://cb?x=1", link.getDataString());
    assertEquals("com.example.app", link.getPackage());
    // As Chrome does: an intent: URL may not pick a component.
    assertNull(link.getComponent());
    assertTrue(link.hasCategory(Intent.CATEGORY_BROWSABLE));
  }

  @Test
  public void theSystemBrowserIsSignedForBrowserPickers() throws Exception {
    // AppAuth's BrowserSelector hashes each browser's GET_SIGNATURES; an unsigned one threw.
    Application app = RuntimeEnvironment.getApplication();
    SystemApps.install(app);

    @SuppressWarnings("deprecation")
    PackageInfo info =
        app.getPackageManager()
            .getPackageInfo(SystemApps.BROWSER, PackageManager.GET_SIGNATURES);

    assertNotNull(info.signatures);
    assertEquals(1, info.signatures.length);
  }
}
