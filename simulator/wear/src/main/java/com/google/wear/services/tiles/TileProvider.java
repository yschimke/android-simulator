package com.google.wear.services.tiles;

import android.content.ComponentName;
import java.util.Objects;

/** The service behind a {@link TileInstance}. */
public class TileProvider {
  private final ComponentName componentName;
  private final int containerType;

  TileProvider(ComponentName componentName, int containerType) {
    this.componentName = componentName;
    this.containerType = containerType;
  }

  public ComponentName getComponentName() {
    return componentName;
  }

  /** One of {@code TilesManager.WIDGET_CONTAINER_TYPE_*}. */
  public int getContainerType() {
    return containerType;
  }

  public String getGroup() {
    return componentName.flattenToString();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof TileProvider
        && ((TileProvider) other).componentName.equals(componentName)
        && ((TileProvider) other).containerType == containerType;
  }

  @Override
  public int hashCode() {
    return Objects.hash(componentName, containerType);
  }

  @Override
  public String toString() {
    return "TileProvider{componentName=" + componentName + ", containerType=" + containerType + "}";
  }
}
