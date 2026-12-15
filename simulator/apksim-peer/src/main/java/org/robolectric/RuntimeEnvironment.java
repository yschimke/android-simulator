package org.robolectric;

import android.app.Application;

/**
 * apksim's stand-in for the one Robolectric call the shared Data Layer makes: the app's {@link
 * Application}, which on apksim is the real {@code ActivityThread}'s.
 */
public final class RuntimeEnvironment {
  private RuntimeEnvironment() {}

  public static Application getApplication() {
    try {
      return (Application)
          Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("apksim peer: no ActivityThread application", e);
    }
  }
}
