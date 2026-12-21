/*
 * Copyright 2026 Yuri Schimke
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ee.schimke.composeai.simulator.aglose;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Ahead-of-time {@code .pack} builder for {@link LazyDexClassProvider}: translates an APK's DEX
 * classes in parallel into {@code <outDir>/<translatorKey>/<dexSha>.pack} and writes an atomic
 * {@code <outDir>/.ready} marker.
 *
 * <p>Designed to run inside {@code AppSimulatorSandbox.converter(...)} (zero network, writing only
 * {@code outDir}) so jailed simulators on {@code sim.coo.ee} can mount the resulting {@code .pack}
 * directory read-only and get 100% disk cache hits without sharing a writable cache across apps.
 *
 * <p>Usage: {@code DexPackPrebuilder <apk> <outDir> [androidJar]}
 */
public final class DexPackPrebuilder {

  public static final String READY_MARKER = ".ready";

  private DexPackPrebuilder() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      System.err.println("usage: DexPackPrebuilder <apk> <outDir> [androidJar]");
      System.exit(2);
    }
    Path apk = Path.of(args[0]);
    Path outDir = Path.of(args[1]);
    Path androidJar = args.length >= 3 && !args[2].isEmpty() ? Path.of(args[2]) : null;
    prebuild(apk, outDir, androidJar, LazyDexClassProvider.computeFramesEnabled());
  }

  public static String prebuild(Path apk, Path outDir, Path androidJar, boolean computeFrames)
      throws Exception {
    Files.createDirectories(outDir);
    String prevPretranslate = System.getProperty(LazyDexClassProvider.PRETRANSLATE_PROPERTY);
    System.setProperty(LazyDexClassProvider.PRETRANSLATE_PROPERTY, "false");
    long t0 = System.nanoTime();
    String stats;
    int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
    try (LazyDexClassProvider provider =
        LazyDexClassProvider.open(
            apk, androidJar, DexPackPrebuilder.class.getClassLoader(), computeFrames, outDir)) {
      provider.prebuildAll(threads);
      stats = provider.statsJson();
    } finally {
      if (prevPretranslate == null) {
        System.clearProperty(LazyDexClassProvider.PRETRANSLATE_PROPERTY);
      } else {
        System.setProperty(LazyDexClassProvider.PRETRANSLATE_PROPERTY, prevPretranslate);
      }
    }
    long ms = (System.nanoTime() - t0) / 1_000_000L;
    Path tmp = outDir.resolve(READY_MARKER + ".tmp." + ProcessHandle.current().pid());
    Path ready = outDir.resolve(READY_MARKER);
    Files.writeString(tmp, stats + "\n", StandardCharsets.UTF_8);
    try {
      Files.move(tmp, ready, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (Exception ignored) {
      Files.move(tmp, ready, StandardCopyOption.REPLACE_EXISTING);
    }
    System.err.println("android-simulator: prebuilt .pack in " + ms + " ms: " + stats);
    return stats;
  }
}
