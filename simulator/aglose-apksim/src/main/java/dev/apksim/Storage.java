/*
 * Not a copy: Android Simulator's stand-in for apksim's class of this name, with only what the
 * copied classes beside it call (see this module's NOTICE).
 */
package dev.apksim;

import java.util.UUID;

/** File names for {@link ElfLoader}. */
final class Storage {
  private Storage() {}

  /** A suffix for a file written beside its final name and renamed into place. */
  static String tmpTag() {
    return "." + UUID.randomUUID() + ".tmp";
  }
}
