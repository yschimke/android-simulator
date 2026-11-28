package androidx.health.connect.client.response;

import androidx.health.connect.client.changes.Change;
import java.util.List;

/** Test mirror of Jetpack {@code ChangesResponse}. */
public final class ChangesResponse {
  private final String nextChangesToken;
  private final boolean hasMore;
  private final boolean changesTokenExpired;
  private final List<Change> changes;

  public ChangesResponse(
      String nextChangesToken, boolean hasMore, boolean changesTokenExpired, List<Change> changes) {
    this.nextChangesToken = nextChangesToken;
    this.hasMore = hasMore;
    this.changesTokenExpired = changesTokenExpired;
    this.changes = changes;
  }

  public String getNextChangesToken() {
    return nextChangesToken;
  }

  public boolean getHasMore() {
    return hasMore;
  }

  public boolean getChangesTokenExpired() {
    return changesTokenExpired;
  }

  public List<Change> getChanges() {
    return changes;
  }
}
