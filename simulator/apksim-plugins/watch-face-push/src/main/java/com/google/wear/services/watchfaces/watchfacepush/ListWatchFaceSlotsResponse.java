package com.google.wear.services.watchfaces.watchfacepush;

import java.util.List;
import java.util.Objects;

/** The app's pushed faces, and how many more it may push. */
public class ListWatchFaceSlotsResponse {
  private final List<WatchFaceSlot> installed;
  private final int available;

  public ListWatchFaceSlotsResponse(List<WatchFaceSlot> installed, int available) {
    this.installed = List.copyOf(installed);
    this.available = available;
  }

  public List<WatchFaceSlot> getInstalledWatchFaceSlots() {
    return installed;
  }

  public int getAvailableSlotCount() {
    return available;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof ListWatchFaceSlotsResponse
        && installed.equals(((ListWatchFaceSlotsResponse) o).installed)
        && available == ((ListWatchFaceSlotsResponse) o).available;
  }

  @Override
  public int hashCode() {
    return Objects.hash(installed, available);
  }
}
