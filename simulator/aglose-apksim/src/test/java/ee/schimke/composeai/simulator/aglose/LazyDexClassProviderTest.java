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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassReader;

public class LazyDexClassProviderTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static Path findFixture(String rel) {
    Path[] candidates = {Path.of("../../" + rel), Path.of(rel)};
    for (Path p : candidates) {
      if (Files.isRegularFile(p)) return p;
    }
    return null;
  }

  @Test
  public void handlesResourceOnlyApkCleanly() throws Exception {
    Path apk = findFixture("simulator/cli/src/test/resources/splits/base.apk");
    assertNotNull("base.apk test fixture not found", apk);
    try (LazyDexClassProvider provider =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), true, null)) {
      assertEquals(0, provider.dexCount());
      assertEquals(0, provider.totalApkClasses());
      assertFalse(provider.hasClass("com/example/Missing.class"));
      assertNull(provider.classBytes("com/example/Missing.class"));
    }
  }

  @Test
  public void translatesSampleApkOnDemandAndCachesToDisk() throws Exception {
    Path apk = findFixture("samples/sysui/build/outputs/apk/debug/sysui-debug.apk");
    if (apk == null) {
      // Sample APK is only present when :samples:sysui:assembleDebug has been built.
      return;
    }
    Path cacheDir = tmp.newFolder("cls-cache").toPath();
    String target = "ee/schimke/composeai/samples/sysui/MainActivity.class";
    byte[] firstBytes;
    try (LazyDexClassProvider provider =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), true, cacheDir)) {
      assertTrue(provider.dexCount() >= 1);
      assertTrue(provider.totalApkClasses() > 100);
      assertEquals(0, provider.translatedCount());
      assertTrue(provider.hasClass(target));

      firstBytes = provider.classBytes(target);
      assertNotNull(firstBytes);
      assertEquals(1, provider.translatedCount());
      assertEquals(0, provider.diskCacheHits());

      ClassReader cr = new ClassReader(firstBytes);
      assertEquals("ee/schimke/composeai/samples/sysui/MainActivity", cr.getClassName());
    }

    // Re-opening against the same cacheDir serves the cached class without re-translating.
    try (LazyDexClassProvider warm =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), true, cacheDir)) {
      byte[] secondBytes = warm.classBytes(target);
      assertArrayEquals(firstBytes, secondBytes);
      assertEquals(0, warm.translatedCount());
      assertEquals(1, warm.diskCacheHits());
    }
  }

  @Test
  public void defaultsToEnabledOnApi37AndHonorsOverrides() {
    String prevSdk = System.getProperty("robolectric.deviceconfig.sdk");
    String prevTrans = System.getProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY);
    try {
      System.clearProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY);
      System.setProperty("robolectric.deviceconfig.sdk", "37");
      assertTrue(LazyDexClassProvider.enabled());
      assertFalse(LazyDexClassProvider.explicitlyEnabled());

      System.setProperty("robolectric.deviceconfig.sdk", "36");
      assertFalse(LazyDexClassProvider.enabled());

      System.setProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY, "apksim");
      assertTrue(LazyDexClassProvider.enabled());
      assertTrue(LazyDexClassProvider.explicitlyEnabled());

      System.setProperty("robolectric.deviceconfig.sdk", "37");
      System.setProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY, "dex2jar");
      assertFalse(LazyDexClassProvider.enabled());
      assertFalse(LazyDexClassProvider.explicitlyEnabled());
    } finally {
      if (prevSdk == null) System.clearProperty("robolectric.deviceconfig.sdk");
      else System.setProperty("robolectric.deviceconfig.sdk", prevSdk);
      if (prevTrans == null) System.clearProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY);
      else System.setProperty(LazyDexClassProvider.TRANSLATOR_PROPERTY, prevTrans);
    }
  }

  @Test
  public void namespacesPackedCacheByComputeFramesMode() throws Exception {
    Path apk = findFixture("samples/sysui/build/outputs/apk/debug/sysui-debug.apk");
    if (apk == null) return;
    Path sharedCache = tmp.newFolder("shared-pack-cache").toPath();
    String target = "ee/schimke/composeai/samples/sysui/MainActivity.class";

    try (LazyDexClassProvider framed =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), true, sharedCache)) {
      assertNotNull(framed.classBytes(target));
      assertEquals(1, framed.translatedCount());
      assertEquals(0, framed.diskCacheHits());
    }

    // Opening with computeFrames=false against the same cache dir must NOT reuse framed pack bytes.
    try (LazyDexClassProvider unframed =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), false, sharedCache)) {
      assertNotNull(unframed.classBytes(target));
      assertEquals(1, unframed.translatedCount());
      assertEquals(0, unframed.diskCacheHits());
    }
  }

  @Test
  public void defaultsComputeFramesToFalseAndPrebuildsPackForDiskHits() throws Exception {
    String prev = System.getProperty(LazyDexClassProvider.COMPUTE_FRAMES_PROPERTY);
    try {
      System.clearProperty(LazyDexClassProvider.COMPUTE_FRAMES_PROPERTY);
      assertFalse(LazyDexClassProvider.computeFramesEnabled());
      System.setProperty(LazyDexClassProvider.COMPUTE_FRAMES_PROPERTY, "true");
      assertTrue(LazyDexClassProvider.computeFramesEnabled());
    } finally {
      if (prev == null) System.clearProperty(LazyDexClassProvider.COMPUTE_FRAMES_PROPERTY);
      else System.setProperty(LazyDexClassProvider.COMPUTE_FRAMES_PROPERTY, prev);
    }

    Path apk = findFixture("samples/sysui/build/outputs/apk/debug/sysui-debug.apk");
    if (apk == null) return;
    Path packDir = tmp.newFolder("prebuild-pack").toPath();
    String stats = DexPackPrebuilder.prebuild(apk, packDir, null, false);
    assertTrue(Files.isRegularFile(packDir.resolve(DexPackPrebuilder.READY_MARKER)));
    assertTrue(stats.contains("\"computeFrames\":false"));

    String target = "ee/schimke/composeai/samples/sysui/MainActivity.class";
    try (LazyDexClassProvider warm =
        LazyDexClassProvider.open(
            apk, null, LazyDexClassProviderTest.class.getClassLoader(), false, packDir)) {
      assertNotNull(warm.classBytes(target));
      assertEquals(0, warm.translatedCount());
      assertEquals(1, warm.diskCacheHits());
    }
  }

  @Test
  public void packedClassCacheRoundTripsV2AndReadsLegacyV1() throws Exception {
    Path root = tmp.newFolder("pack-v2-v1").toPath();
    String key = "test-key";
    String[] names = new String[] {"00000001-nf.pack", "00000002-nf.pack"};

    // Write v2 packs via PackedClassCache.flush().
    PackedClassCache writer = new PackedClassCache(root, key, "apk1", names);
    assertFalse(writer.allPacksPresent());
    byte[] a = new byte[] {1, 2, 3, 4};
    byte[] b = new byte[] {5, 6, 7, 8, 9};
    writer.put(0, "com/example/A", a);
    writer.put(1, "com/example/B", b);
    writer.flush();

    // Read v2 packs back via mmap + flat index.
    PackedClassCache reader = new PackedClassCache(root, key, "apk1", names);
    assertTrue(reader.allPacksPresent());
    org.junit.Assert.assertArrayEquals(a, reader.get(0, "com/example/A"));
    org.junit.Assert.assertArrayEquals(b, reader.get(1, "com/example/B"));
    java.util.Map<String, PackedClassCache.Slice> flat = reader.buildFlatIndex();
    assertEquals(2, flat.size());
    org.junit.Assert.assertArrayEquals(a, flat.get("com/example/A").copy());
    org.junit.Assert.assertArrayEquals(b, flat.get("com/example/B").copy());

    // Write a legacy v1 pack file and verify PackedClassCache still reads it cleanly.
    Path v1Dir = root.resolve("legacy-v1");
    Files.createDirectories(v1Dir);
    Path v1File = v1Dir.resolve("deadbeef-nf.pack");
    try (java.io.DataOutputStream out = new java.io.DataOutputStream(Files.newOutputStream(v1File))) {
      out.writeInt(0x41504B43); // MAGIC
      out.writeInt(1); // VERSION_V1
      out.writeInt(1); // count
      byte[] nameBytes = "com/example/Legacy".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      out.writeShort(nameBytes.length);
      out.write(nameBytes);
      out.writeInt(3);
      out.write(new byte[] {9, 8, 7});
    }
    PackedClassCache v1Reader =
        new PackedClassCache(root, "legacy-v1", "apk2", new String[] {"deadbeef-nf.pack"});
    assertTrue(v1Reader.allPacksPresent());
    org.junit.Assert.assertArrayEquals(new byte[] {9, 8, 7}, v1Reader.get(0, "com/example/Legacy"));

    // Corrupt v2 and v1 packs with Integer.MAX_VALUE payload length must be rejected (no overflow).
    Path badDir = root.resolve("corrupt");
    Files.createDirectories(badDir);
    Path badV2 = badDir.resolve("bad-v2.pack");
    try (java.io.DataOutputStream out = new java.io.DataOutputStream(Files.newOutputStream(badV2))) {
      out.writeInt(0x41504B43); // MAGIC
      out.writeInt(2); // VERSION_V2
      out.writeInt(1); // count
      out.writeInt(20); // indexOffset
      out.writeInt(0); // 4-byte dummy payload
      byte[] nameBytes = "com/example/Bad".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      out.writeShort(nameBytes.length);
      out.write(nameBytes);
      out.writeInt(16); // dataOff
      out.writeInt(Integer.MAX_VALUE); // dataLen overflow
    }
    PackedClassCache badV2Reader =
        new PackedClassCache(root, "corrupt", "apk3", new String[] {"bad-v2.pack"});
    assertFalse(badV2Reader.allPacksPresent());
    org.junit.Assert.assertNull(badV2Reader.get(0, "com/example/Bad"));
  }
}
