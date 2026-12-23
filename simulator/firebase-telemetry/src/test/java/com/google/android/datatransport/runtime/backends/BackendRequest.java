package com.google.android.datatransport.runtime.backends;

import com.google.android.datatransport.runtime.EventInternal;
import java.util.List;

/** Test-only stand-in for a batch of two events. */
public class BackendRequest {
  public Iterable<EventInternal> getEvents() {
    return List.of(new EventInternal(), new EventInternal());
  }
}
