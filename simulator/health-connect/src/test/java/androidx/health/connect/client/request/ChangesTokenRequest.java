package androidx.health.connect.client.request;

import androidx.health.connect.client.records.Record;
import java.util.Set;

/** Test mirror of Jetpack {@code ChangesTokenRequest}. */
public final class ChangesTokenRequest {
  private final Set<Class<? extends Record>> recordTypes;

  public ChangesTokenRequest(Set<Class<? extends Record>> recordTypes) {
    this.recordTypes = recordTypes;
  }

  public Set<Class<? extends Record>> getRecordTypes() {
    return recordTypes;
  }
}
