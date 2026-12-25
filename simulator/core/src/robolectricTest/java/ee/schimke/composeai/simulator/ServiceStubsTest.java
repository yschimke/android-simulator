package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.os.IBinder;
import android.os.IInterface;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowServiceManager;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * {@link ServiceStubs}: a call to a system service that Robolectric answers from an empty proxy is
 * counted and still answered as before; one a delegate or a stand-in answers is not counted.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowServiceManager.class})
public class ServiceStubsTest {

  @BeforeEach
  public void setUp() {
    ServiceStubs.clear();
  }

  @Test
  public void aCallNothingAnswersIsCountedAndStillReturnsTheDefault() throws Exception {
    IInterface uiMode = service("uimode");

    assertEquals(0, uiMode.getClass().getMethod("getCurrentModeType").invoke(uiMode));
    assertEquals(0, uiMode.getClass().getMethod("getCurrentModeType").invoke(uiMode));

    assertEquals(
        List.of(
            new ServiceStubs.Entry(
                "uimode", "android.app.IUiModeManager", "getCurrentModeType", "int", 2)),
        ServiceStubs.entries());
  }

  @Test
  public void theMostCalledMethodIsFirst() throws Exception {
    IInterface uiMode = service("uimode");
    IInterface search = service("search");

    search.getClass().getMethod("getSearchablesInGlobalSearch").invoke(search);
    for (int i = 0; i < 3; i++) uiMode.getClass().getMethod("getNightMode").invoke(uiMode);

    List<ServiceStubs.Entry> entries = ServiceStubs.entries();
    assertEquals("getNightMode", entries.get(0).method());
    assertEquals(3, entries.get(0).count());
    assertEquals("search", entries.get(1).service());
    assertEquals("List", entries.get(1).returns());
  }

  @Test
  public void whatADelegateAnswersIsNotCounted() throws Exception {
    IInterface router = service("media_router");

    // Robolectric's MediaRouterServiceDelegate has this one, and no setDiscoveryRequest.
    assertNotNull(router.getClass().getMethod("getSystemSessionInfo").invoke(router));
    assertTrue(ServiceStubs.entries().isEmpty());

    Class<?> client = Class.forName("android.media.IMediaRouterClient");
    router
        .getClass()
        .getMethod("requestSetVolume", client, String.class, int.class)
        .invoke(router, null, "route", 3);
    assertEquals("requestSetVolume", ServiceStubs.entries().get(0).method());
    assertEquals("void", ServiceStubs.entries().get(0).returns());
  }

  @Test
  public void aServiceNobodyAsksForIsNotMade() throws Exception {
    service("uimode");

    assertFalse(ServiceStubs.watched().contains("wifiscanner"));
  }

  @Test
  public void aStandInsServiceIsLeftAlone() throws Exception {
    DeviceStorage.install(RuntimeEnvironment.getApplication());

    IInterface storage = service("mount");
    assertFalse(ServiceStubs.watched().contains("mount"));
    storage
        .getClass()
        .getMethod("getVolumeList", int.class, String.class, int.class)
        .invoke(storage, 0, "com.example", 0);
    assertTrue(ServiceStubs.entries().isEmpty());
  }

  @Test
  public void asBinderAndObjectsMethodsAreNotCalls() throws Exception {
    IInterface uiMode = service("uimode");

    uiMode.asBinder();
    assertNotNull(uiMode.toString());
    assertEquals(uiMode, uiMode);
    assertTrue(ServiceStubs.entries().isEmpty());
  }

  @Test
  public void askingAgainWrapsNothingTwice() throws Exception {
    service("uimode");
    IInterface uiMode = service("uimode");

    uiMode.getClass().getMethod("getNightMode").invoke(uiMode);

    assertEquals(1, ServiceStubs.entries().get(0).count());
  }

  @Test
  public void theCommandListsAndClears() throws Exception {
    IInterface uiMode = service("uimode");
    uiMode.getClass().getMethod("getNightMode").invoke(uiMode);
    uiMode.getClass().getMethod("getCurrentModeType").invoke(uiMode);
    uiMode.getClass().getMethod("getCurrentModeType").invoke(uiMode);

    JSONObject report = ServiceStubs.command(new JSONObject().put("max", 1));
    assertEquals(1, report.getJSONArray("stubs").length());
    JSONObject first = report.getJSONArray("stubs").getJSONObject(0);
    assertEquals("uimode", first.getString("service"));
    assertEquals("android.app.IUiModeManager", first.getString("interface"));
    assertEquals("getCurrentModeType", first.getString("method"));
    assertEquals("int", first.getString("returns"));
    assertEquals(2, first.getLong("count"));
    assertEquals(2, report.getInt("methods"));
    assertEquals(3, report.getLong("calls"));
    assertTrue(report.getBoolean("truncated"));
    assertTrue(ServiceStubs.watched().contains("uimode"));
    assertEquals(ServiceStubs.watched().size(), report.getInt("services"));

    assertTrue(ServiceStubs.command(new JSONObject().put("op", "clear")).getBoolean("cleared"));
    assertEquals(0, ServiceStubs.command(new JSONObject()).getJSONArray("stubs").length());
    assertThrows(
        IllegalArgumentException.class,
        () -> ServiceStubs.command(new JSONObject().put("op", "reset")));
  }

  /** The interface an app's manager gets for [name]: {@code IFoo.Stub.asInterface}'s local one. */
  private static IInterface service(String name) throws Exception {
    IBinder binder =
        ReflectionHelpers.callStaticMethod(
            Class.forName("android.os.ServiceManager"),
            "getService",
            ClassParameter.from(String.class, name));
    return binder.queryLocalInterface(binder.getInterfaceDescriptor());
  }
}
