package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.IBinder;
import android.os.Parcel;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

/** {@code --browser device}'s package: what a Custom Tabs client and a browser picker find. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class DeviceBrowserTest {

  private Application app;

  @BeforeEach
  public void install() {
    app = RuntimeEnvironment.getApplication();
    SystemApps.install(app);
    DeviceBrowser.registerPackage(app);
  }

  @Test
  public void customTabsClientsFindTheBrowsersService() {
    // CustomTabsClient.getPackageName and AppAuth's BrowserSelector ask this.
    Intent service =
        new Intent(DeviceBrowser.ACTION_CUSTOM_TABS_CONNECTION).setPackage(SystemApps.BROWSER);
    List<ResolveInfo> found = app.getPackageManager().queryIntentServices(service, 0);

    assertEquals(1, found.size());
    assertEquals(SystemApps.BROWSER, found.get(0).serviceInfo.packageName);
  }

  @Test
  public void bindingTheServiceAnswersEveryCallWithZero() throws Exception {
    IBinder[] bound = new IBinder[1];
    Intent service =
        new Intent(DeviceBrowser.ACTION_CUSTOM_TABS_CONNECTION).setPackage(SystemApps.BROWSER);
    assertTrue(
        app.bindService(
            service,
            new ServiceConnection() {
              @Override
              public void onServiceConnected(ComponentName name, IBinder binder) {
                bound[0] = binder;
              }

              @Override
              public void onServiceDisconnected(ComponentName name) {}
            },
            Context.BIND_AUTO_CREATE));
    ShadowLooper.idleMainLooper();
    assertNotNull(bound[0]);

    // ICustomTabsService.warmup(0L), as its generated proxy sends it.
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    data.writeInterfaceToken(DeviceBrowser.CustomTabsConnection.DESCRIPTOR);
    data.writeLong(0L);
    assertTrue(bound[0].transact(IBinder.FIRST_CALL_TRANSACTION + 1, data, reply, 0));
    reply.setDataPosition(0);
    reply.readException();
    assertEquals(0, reply.readInt());
  }

  @Test
  public void withoutChromiumALinkIsHandedOffAndTheEngineIsTriedOnce() {
    int[] tries = new int[1];
    DeviceBrowser.Engine before = DeviceBrowser.engine;
    DeviceBrowser.engine =
        () -> {
          tries[0]++;
          throw new IllegalStateException("--browser device needs a Chromium: none found");
        };
    try {
      System.setProperty(ScriptBrowser.PROPERTY, DeviceBrowser.DEVICE);
      Protocol protocol = Protocol.create();
      DeviceBrowser browser =
          DeviceBrowser.installIfEnabled(app, protocol, new Navigator(app, protocol));
      Intent link =
          new Intent(Intent.ACTION_VIEW, Uri.parse("http://10.0.2.2:8123/auth/authorize"))
              .addCategory(Intent.CATEGORY_BROWSABLE);

      // Not taken: the next system UI (Handoffs) reports it and cancels a waiting caller.
      assertFalse(browser.handle(link, 7, null));
      assertTrue(browser.unavailable, browser.unavailable.contains("needs a Chromium"));
      assertFalse(browser.handle(link, 8, null));
      assertEquals("tried once, then handed off without trying", 1, tries[0]);
    } finally {
      DeviceBrowser.engine = before;
      System.clearProperty(ScriptBrowser.PROPERTY);
    }
  }

  @Test
  public void startAsksForTheEngineBeforeAnyLink() throws Exception {
    DeviceBrowser.Engine before = DeviceBrowser.engine;
    DeviceBrowser.engine =
        () -> {
          throw new IllegalStateException("--browser device needs a Chromium: none found");
        };
    try {
      System.setProperty(ScriptBrowser.PROPERTY, DeviceBrowser.DEVICE);
      Protocol protocol = Protocol.create();
      DeviceBrowser browser =
          DeviceBrowser.installIfEnabled(app, protocol, new Navigator(app, protocol));

      // Not known until something starts it: no `available` yet.
      assertFalse(browser.command(new org.json.JSONObject()).has("available"));
      org.json.JSONObject started = browser.command(new org.json.JSONObject().put("start", true));
      assertFalse(started.getBoolean("available"));
      assertTrue(started.getString("error"), started.getString("error").contains("Chromium"));
    } finally {
      DeviceBrowser.engine = before;
      System.clearProperty(ScriptBrowser.PROPERTY);
    }
  }

  /** An activity that starts the browser for a result, as AppAuth's management activity may. */
  public static final class Requester extends android.app.Activity {
    int requestCode = -1;
    int resultCode = 99;

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
      this.requestCode = requestCode;
      this.resultCode = resultCode;
    }
  }

  @Test
  public void aCallerWaitingForTheBrowsersResultGetsCancelledWhenItCloses() {
    DeviceBrowser.Engine before = DeviceBrowser.engine;
    // An engine that is there for the link, but whose page never opens: no Chromium here.
    boolean[] first = {true};
    DeviceBrowser.engine =
        () -> {
          if (first[0]) {
            first[0] = false;
            return null;
          }
          throw new IllegalStateException("no page in this test");
        };
    try {
      System.setProperty(ScriptBrowser.PROPERTY, DeviceBrowser.DEVICE);
      Protocol protocol = Protocol.create();
      Navigator navigator = new Navigator(app, protocol);
      DeviceBrowser browser = DeviceBrowser.installIfEnabled(app, protocol, navigator);
      Requester requester = new Requester();
      navigator.startHome(
          requester,
          new Intent(Intent.ACTION_MAIN).setComponent(new ComponentName(app, Requester.class)));
      // An implicit link, as the app starts it: the browser's screen runs an explicit copy.
      Intent link =
          new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/sign-in"))
              .addCategory(Intent.CATEGORY_BROWSABLE);
      requester.startActivityForResult(link, 42);
      org.robolectric.Shadows.shadowOf(app).clearNextStartedActivities();

      assertTrue(browser.handle(link, 42, requester));
      navigator.finishTop(android.view.Display.DEFAULT_DISPLAY);

      assertEquals(42, requester.requestCode);
      assertEquals(android.app.Activity.RESULT_CANCELED, requester.resultCode);
    } finally {
      DeviceBrowser.engine = before;
      System.clearProperty(ScriptBrowser.PROPERTY);
    }
  }

  @Test
  public void theBrowserActivityTakesEveryConfigurationChange() throws Exception {
    ActivityInfo info = app.getPackageManager().getActivityInfo(DeviceBrowser.ACTIVITY, 0);
    assertEquals(~0, info.configChanges);
  }

  @Test
  public void anHttpLinkIsTheBrowsersAndAnAppsSchemeIsNot() {
    Intent link =
        new Intent(Intent.ACTION_VIEW, Uri.parse("http://10.0.2.2:8123/auth/authorize"))
            .addCategory(Intent.CATEGORY_BROWSABLE);
    assertTrue(ScriptBrowser.isBrowserLink(app, link));
    assertFalse(
        ScriptBrowser.isBrowserLink(
            app, new Intent(Intent.ACTION_VIEW, Uri.parse("rcha://auth-callback?code=1"))));
  }
}
