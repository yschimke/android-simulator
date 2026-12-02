package com.google.wear.services.complications;

/** A slot of the active watch face whose data source belongs to the calling app. */
public final class ActiveComplicationConfig {

  /** {@code TargetWatchFaceSafety.DEFAULT}: the face is not a safe watch face. */
  public static final int TARGET_WATCH_FACE_SAFETY_DEFAULT = 0;

  private final ComplicationSlotConfig config;
  private final int targetWatchFaceSafety;

  public ActiveComplicationConfig(ComplicationSlotConfig config, int targetWatchFaceSafety) {
    this.config = config;
    this.targetWatchFaceSafety = targetWatchFaceSafety;
  }

  public ComplicationSlotConfig getConfig() {
    return config;
  }

  public int getTargetWatchFaceSafety() {
    return targetWatchFaceSafety;
  }
}
