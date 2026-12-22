package com.google.wear.services.tiles;

import java.util.Objects;

/** One tile or Wear Widget in the carousel, as {@link TilesManager} lists it. */
public class TileInstance {
  private final int id;
  private final TileProvider provider;

  TileInstance(int id, TileProvider provider) {
    this.id = id;
    this.provider = provider;
  }

  public int getId() {
    return id;
  }

  public TileProvider getTileProvider() {
    return provider;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof TileInstance
        && ((TileInstance) other).id == id
        && ((TileInstance) other).provider.equals(provider);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id, provider);
  }

  @Override
  public String toString() {
    return "TileInstance{id=" + id + ", tileProvider=" + provider + "}";
  }
}
