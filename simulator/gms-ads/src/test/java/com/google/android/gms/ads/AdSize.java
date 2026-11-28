package com.google.android.gms.ads;

import android.content.Context;

public final class AdSize {
  public static final AdSize BANNER = new AdSize(320, 50);
  public static final AdSize LARGE_BANNER = new AdSize(320, 100);
  public static final AdSize MEDIUM_RECTANGLE = new AdSize(300, 250);

  private final int width;
  private final int height;

  public AdSize(int width, int height) {
    this.width = width;
    this.height = height;
  }

  public int getWidth() {
    return width;
  }

  public int getHeight() {
    return height;
  }

  public int getWidthInPixels(Context context) {
    return width;
  }

  public int getHeightInPixels(Context context) {
    return height;
  }
}
