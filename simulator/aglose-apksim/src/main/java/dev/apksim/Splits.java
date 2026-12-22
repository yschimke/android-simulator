/*
 * Not a copy: Android Simulator's stand-in for apksim's class of this name, with only what the
 * copied classes beside it call (see this module's NOTICE).
 */
package dev.apksim;

import java.nio.file.Path;
import java.util.List;

/** Split APKs: none, as the launcher has already extracted the libraries ({@link ElfLoaderBridge}). */
final class Splits {
  private Splits() {}

  static List<Path> splitPaths() {
    return List.of();
  }
}
