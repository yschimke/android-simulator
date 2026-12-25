package android.credentials;

import android.app.PendingIntent;
import java.util.Set;

/** Not in the SDK. */
public class PrepareGetCredentialResponseInternal {
  public PrepareGetCredentialResponseInternal(
      boolean hasQueryApiPermission,
      Set<String> credentialResultTypes,
      boolean hasAuthenticationResults,
      boolean hasRemoteResults,
      PendingIntent pendingIntent) {}
}
