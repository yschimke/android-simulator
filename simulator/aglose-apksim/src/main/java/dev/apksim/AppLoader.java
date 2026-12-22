/*
 * Not a copy: Android Simulator's stand-in for apksim's class of this name, with only what the
 * copied classes beside it call (see this module's NOTICE).
 */
package dev.apksim;

/** apksim's loader of the app's classes. Here that is Robolectric's, which {@link JniNames} knows. */
final class AppLoader {
  private AppLoader() {}

  static boolean isCurrent(ClassLoader loader) {
    return false;
  }
}
