package com.google.wear.services.watchfaces.watchfacepush;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** One pushed face. */
public final class WatchFaceSlot {
  private final String slotId;
  private final String packageName;
  private final long versionCode;
  private final Map<String, String> metaData;

  public WatchFaceSlot(
      String slotId, String packageName, long versionCode, Map<String, String> metaData) {
    this.slotId = slotId;
    this.packageName = packageName;
    this.versionCode = versionCode;
    this.metaData = Map.copyOf(metaData);
  }

  public String getSlotId() {
    return slotId;
  }

  public String getPackageName() {
    return packageName;
  }

  public long getVersionCode() {
    return versionCode;
  }

  /** What the manifest's {@code <meta-data>} of that name has. */
  public List<String> getMetaDataValues(String key) {
    String value = metaData.get(key);
    return value == null ? List.of() : List.of(value);
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof WatchFaceSlot)) return false;
    WatchFaceSlot other = (WatchFaceSlot) o;
    return slotId.equals(other.slotId)
        && packageName.equals(other.packageName)
        && versionCode == other.versionCode
        && metaData.equals(other.metaData);
  }

  @Override
  public int hashCode() {
    return Objects.hash(slotId, packageName, versionCode, metaData);
  }
}
