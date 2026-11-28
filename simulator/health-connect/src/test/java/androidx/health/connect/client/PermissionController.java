package androidx.health.connect.client;

import java.util.Set;

/** Test mirror of Jetpack {@code androidx.health.connect.client.PermissionController}. */
public interface PermissionController {
  Set<String> getGrantedPermissions();

  void revokeAllPermissions();
}
