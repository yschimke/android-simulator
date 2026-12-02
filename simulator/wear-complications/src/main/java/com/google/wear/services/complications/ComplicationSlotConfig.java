package com.google.wear.services.complications;

import android.content.ComponentName;

/** One complication slot on the active watch face: its id, data source and the type it shows. */
public final class ComplicationSlotConfig {

  private final int id;
  private final ComponentName providerComponent;
  private final int dataType;

  public ComplicationSlotConfig(int id, ComponentName providerComponent, int dataType) {
    this.id = id;
    this.providerComponent = providerComponent;
    this.dataType = dataType;
  }

  public int getId() {
    return id;
  }

  public ComponentName getProviderComponent() {
    return providerComponent;
  }

  /** The wire type, {@code ComplicationType.toWireComplicationType()}. */
  public int getDataType() {
    return dataType;
  }
}
