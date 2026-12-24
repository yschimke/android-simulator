package ee.schimke.composeai.simulator.privacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SdkAttributionTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void attributesKnownSdksAndSkipsTransportFrames() {
    SdkAttribution attribution = SdkAttribution.defaults();

    SdkAttribution.SdkInfo firebase =
        attribution.attributeFrames(
            List.of(
                "okhttp3.RealCall.execute(RealCall.kt:154)",
                "com.google.firebase.analytics.FirebaseAnalytics.logEvent(FirebaseAnalytics.java:90)",
                "com.example.shop.MainActivity.onCreate(MainActivity.kt:20)"),
            "com.example.shop");
    assertEquals("com.google.firebase.analytics", firebase.id());
    assertEquals("Firebase Analytics", firebase.name());
    assertFalse(firebase.isApp());

    SdkAttribution.SdkInfo ads =
        attribution.attributeFrames(
            List.of(
                "com.google.android.gms.ads.identifier.AdvertisingIdClient.getAdvertisingIdInfo(Unknown)",
                "com.example.shop.MainActivity.onCreate(MainActivity.kt:25)"),
            "com.example.shop");
    assertEquals("com.google.android.gms.ads", ads.id());
    assertEquals("advertising", ads.role());

    SdkAttribution.SdkInfo app =
        attribution.attributeFrames(
            List.of(
                "okhttp3.RealCall.execute(RealCall.kt:154)",
                "com.example.shop.network.ApiClient.fetch(ApiClient.kt:42)"),
            "com.example.shop");
    assertEquals("com.example.shop", app.id());
    assertTrue(app.isApp());
  }

  @Test
  public void indexesApkMavenCoordinatesAndEnrichesVersions() throws Exception {
    File apk = temp.newFile("sample.apk");
    try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
      zip.putNextEntry(new ZipEntry("META-INF/com.google.firebase_firebase-analytics.version"));
      zip.write("22.1.0\n".getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();

      zip.putNextEntry(new ZipEntry("META-INF/custom-sdk_release.kotlin_module"));
      zip.write(new byte[] {1, 2, 3});
      zip.closeEntry();

      zip.putNextEntry(new ZipEntry("META-INF/maven/com.acme.tracker/acme-sdk/pom.properties"));
      zip.write(
          "groupId=com.acme.tracker\nartifactId=acme-sdk\nversion=3.4.5\n"
              .getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }

    SdkAttribution attribution = SdkAttribution.fromApk(apk);
    assertEquals(3, attribution.apkLibraries().size());

    SdkAttribution.SdkInfo firebase =
        attribution.attributeFrames(
            List.of("com.google.firebase.analytics.FirebaseAnalytics.logEvent(Unknown)"),
            "com.example.app");
    assertEquals("22.1.0", firebase.version());
    assertEquals("com.google.firebase:firebase-analytics", firebase.mavenCoordinate());

    SdkAttribution.SdkInfo acme =
        attribution.attributeFrames(
            List.of("com.acme.tracker.Beacon.send(Beacon.kt:12)"), "com.example.app");
    assertEquals("com.acme.tracker", acme.id());
    assertEquals("3.4.5", acme.version());
  }

  @Test
  public void identifiesKnownTrackerHosts() {
    assertTrue(SdkAttribution.isTrackerHost("app-measurement.com"));
    assertTrue(SdkAttribution.isTrackerHost("region1.app-measurement.com"));
    assertTrue(SdkAttribution.isTrackerHost("googleads.g.doubleclick.net"));
    assertFalse(SdkAttribution.isTrackerHost("api.example.com"));
    assertEquals("com.google.firebase.analytics", SdkAttribution.trackerSdkForHost("app-measurement.com"));
  }
}
