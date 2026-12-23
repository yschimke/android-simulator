package ee.schimke.composeai.simulator.firebase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.android.datatransport.runtime.backends.BackendRequest;
import com.google.android.datatransport.runtime.backends.BackendResponse;
import com.google.firebase.installations.remote.InstallationResponse;
import com.google.firebase.installations.remote.TokenResult;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class FirebaseBackendTest {
  private final ClassLoader loader = getClass().getClassLoader();

  @Before
  @After
  public void reset() {
    System.clearProperty(FirebaseBackend.PROPERTY_LIVE);
    FirebaseBackend.reset();
  }

  @Test
  public void theRealFirebaseIsOffUnlessAskedFor() {
    assertFalse(FirebaseBackend.live());
    System.setProperty(FirebaseBackend.PROPERTY_LIVE, "true");
    assertTrue(FirebaseBackend.live());
  }

  @Test
  public void hostsAppsFetchFromByUrlStayReachable() {
    for (String host : FirebaseBackend.HOSTS) {
      assertFalse(host, host.contains("firebasestorage") || host.contains("cloudfunctions"));
    }
  }

  @Test
  public void anUploadIsTakenAndCounted() {
    Object response = FirebaseBackend.acceptUpload(new BackendRequest(), loader);

    assertEquals(0, ((BackendResponse) response).waitMillis);
    assertEquals(2, FirebaseBackend.uploadsKept());
  }

  @Test
  public void anInstallationKeepsTheIdTheSdkProposed() {
    InstallationResponse response =
        (InstallationResponse) FirebaseBackend.createInstallation("fid-1", loader);

    assertEquals("fid-1", response.fid);
    assertEquals(InstallationResponse.ResponseCode.OK, response.code);
    assertFalse(response.refreshToken.isEmpty());
    assertEquals(TokenResult.ResponseCode.OK, response.authToken.code);
    assertTrue(response.authToken.expires > 3600);
  }
}
