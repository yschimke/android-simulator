/*
 * Not a copy: Android Simulator's stand-in for apksim's class of this name, with only what the
 * copied classes beside it call (see this module's NOTICE).
 */
package dev.apksim;

import java.lang.reflect.Method;

/** apksim has the parsers that app code gets be Android's. Here they are whatever Robolectric has. */
final class AndroidXml {
  private AndroidXml() {}

  static Method reflected(Method method) {
    return method;
  }
}
