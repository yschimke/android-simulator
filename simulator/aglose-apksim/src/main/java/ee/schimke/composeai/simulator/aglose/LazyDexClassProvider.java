/*
 * Copyright 2026 The apksim authors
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
 *
 * On-demand DEX -> JVM class provider backed by the adapted aglose/apksim
 * DEX translator, packed per-DEX class cache, and parallel baseline-profile /
 * load-hint pre-translation.
 */
package ee.schimke.composeai.simulator.aglose;

import dev.apksim.BaselineProfile;
import dev.apksim.dex.ClassTranslator;
import dev.apksim.dex.DexFile;
import dev.apksim.dex.Hierarchy;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/**
 * Translates an APK's {@code classes*.dex} entries to JVM bytecode on demand, one class at a time,
 * when requested by {@code SimulatorSandboxClassLoader}.
 *
 * <p>Enabled by default on API 37, or via {@code ANDROID_SIMULATOR_DEX_TRANSLATOR=apksim} / {@code
 * -Dcomposeai.simulator.dexTranslator=apksim}.
 */
public final class LazyDexClassProvider implements Closeable {

  public static final int DEFAULT_API_LEVEL = 37;
  public static final String TRANSLATOR_PROPERTY = "composeai.simulator.dexTranslator";
  public static final String TRANSLATOR_ENV = "ANDROID_SIMULATOR_DEX_TRANSLATOR";
  public static final String COMPUTE_FRAMES_PROPERTY =
      "composeai.simulator.dexTranslator.computeFrames";
  public static final String COMPUTE_FRAMES_ENV = "ANDROID_SIMULATOR_DEX_COMPUTE_FRAMES";
  public static final String ANDROID_JAR_PROPERTY = "composeai.simulator.dexTranslator.androidJar";
  public static final String CACHE_DIR_PROPERTY = "composeai.simulator.dexTranslator.cacheDir";
  public static final String CACHE_DIR_ENV = "ANDROID_SIMULATOR_DEX_CACHE_DIR";
  public static final String PRETRANSLATE_PROPERTY =
      "composeai.simulator.dexTranslator.pretranslate";
  public static final String PRETRANSLATE_ENV = "ANDROID_SIMULATOR_DEX_PRETRANSLATE";

  private static final Pattern DEX_NAME = Pattern.compile("classes(\\d*)\\.dex");
  private static final int ACC_INTERFACE = Opcodes.ACC_INTERFACE;
  private static final int MAX_PRETRANSLATE = 4096;

  private static String config(String prop, String env, String defaultValue) {
    String v = System.getProperty(prop);
    if (v != null && !v.isBlank()) return v;
    v = System.getenv(env);
    if (v != null && !v.isBlank()) return v;
    return defaultValue;
  }

  public static boolean explicitlyEnabled() {
    return "apksim".equalsIgnoreCase(config(TRANSLATOR_PROPERTY, TRANSLATOR_ENV, ""));
  }

  public static boolean enabled() {
    String configured = config(TRANSLATOR_PROPERTY, TRANSLATOR_ENV, "");
    if ("apksim".equalsIgnoreCase(configured)) return true;
    if ("dex2jar".equalsIgnoreCase(configured)) return false;
    return Integer.getInteger("robolectric.deviceconfig.sdk", 0) == DEFAULT_API_LEVEL;
  }

  public static boolean computeFramesEnabled() {
    // SimulatorJvm passes -XX:-BytecodeVerificationRemote, so stack-map frames are not needed at
    // runtime and skipping ASM COMPUTE_FRAMES avoids expensive hierarchy walks during translation.
    return Boolean.parseBoolean(config(COMPUTE_FRAMES_PROPERTY, COMPUTE_FRAMES_ENV, "false"));
  }

  public static boolean pretranslateEnabled() {
    return Boolean.parseBoolean(config(PRETRANSLATE_PROPERTY, PRETRANSLATE_ENV, "true"));
  }

  static Path defaultCacheDir() {
    String configured = config(CACHE_DIR_PROPERTY, CACHE_DIR_ENV, null);
    if (configured != null) {
      if ("none".equalsIgnoreCase(configured) || "off".equalsIgnoreCase(configured)) return null;
      return Path.of(configured);
    }
    String xdg = System.getenv("XDG_CACHE_HOME");
    if (xdg != null && !xdg.isBlank()) {
      return Path.of(xdg, "composeai", "apksim-classes");
    }
    String home = System.getProperty("user.home");
    if (home != null && !home.isBlank()) {
      return Path.of(home, ".cache", "composeai", "apksim-classes");
    }
    return null;
  }

  private record TypeHeader(String superName, String[] interfaces, boolean isInterface) {}

  private static final TypeHeader MISSING_HEADER =
      new TypeHeader("java/lang/Object", new String[0], false);

  private final int dexCount;
  private final List<DexFile> dexes;
  private final ThreadLocal<DexFile[]> threadDexes;
  private final Map<String, Integer> classIndex;
  private final Map<String, PackedClassCache.Slice> packedIndex;
  private final Set<String> dexInterfaces;
  private final ZipFile androidJar;
  private final ClassLoader fallbackLoader;
  private final boolean computeFrames;
  private final PackedClassCache packCache;
  private final ProhibitedPackages prohibited;

  private final Map<String, byte[]> memoryCache = new ConcurrentHashMap<>();
  private final Map<String, CompletableFuture<byte[]>> inFlight = new ConcurrentHashMap<>();
  private final Map<String, TypeHeader> externalHeaders = new ConcurrentHashMap<>();

  private final long initNanos;
  private final AtomicInteger translatedCount = new AtomicInteger();
  private final AtomicInteger pretranslatedCount = new AtomicInteger();
  private final AtomicInteger diskCacheHits = new AtomicInteger();
  private final AtomicInteger frameFallbacks = new AtomicInteger();
  private final AtomicLong translateNanos = new AtomicLong();
  private final ConcurrentLinkedQueue<String> pretranslateQueue = new ConcurrentLinkedQueue<>();
  private volatile boolean stopPretranslate;

  private LazyDexClassProvider(
      int dexCount,
      List<DexFile> dexes,
      Map<String, Integer> classIndex,
      Map<String, PackedClassCache.Slice> packedIndex,
      Set<String> dexInterfaces,
      ZipFile androidJar,
      ClassLoader fallbackLoader,
      boolean computeFrames,
      PackedClassCache packCache,
      List<String> seeds,
      long initNanos) {
    this.dexCount = dexCount;
    this.dexes = dexes;
    this.classIndex = classIndex;
    this.packedIndex = packedIndex;
    this.dexInterfaces = dexInterfaces;
    this.androidJar = androidJar;
    this.fallbackLoader = fallbackLoader;
    this.computeFrames = computeFrames;
    this.packCache = packCache;
    this.prohibited =
        new ProhibitedPackages((packedIndex != null ? packedIndex : classIndex).keySet());
    this.initNanos = initNanos;
    this.threadDexes =
        dexes.isEmpty()
            ? null
            : ThreadLocal.withInitial(
                () -> {
                  DexFile[] copies = new DexFile[dexes.size()];
                  for (int i = 0; i < dexes.size(); i++) {
                    copies[i] = dexes.get(i).view();
                  }
                  return copies;
                });
    if (packedIndex == null && pretranslateEnabled() && !seeds.isEmpty()) {
      startPretranslate(seeds);
    }
  }

  public static LazyDexClassProvider open(Path apk, ClassLoader fallbackLoader) throws IOException {
    String androidJarProp = System.getProperty(ANDROID_JAR_PROPERTY);
    Path androidJarPath =
        (androidJarProp != null && !androidJarProp.isBlank()) ? Path.of(androidJarProp) : null;
    return open(apk, androidJarPath, fallbackLoader, computeFramesEnabled(), defaultCacheDir());
  }

  public static LazyDexClassProvider open(
      Path apk,
      Path androidJarPath,
      ClassLoader fallbackLoader,
      boolean computeFrames,
      Path cacheDir)
      throws IOException {
    long t0 = System.nanoTime();
    List<String> dexNames = new ArrayList<>();
    List<Integer> dexCrcs = new ArrayList<>();
    List<ZipEntry> dexEntries = new ArrayList<>();
    ZipEntry baselineEntry = null;
    try (ZipFile zip = new ZipFile(apk.toFile())) {
      Enumeration<? extends ZipEntry> entries = zip.entries();
      while (entries.hasMoreElements()) {
        ZipEntry e = entries.nextElement();
        String name = e.getName();
        if (DEX_NAME.matcher(name).matches()) {
          dexEntries.add(e);
        } else if (BaselineProfile.ENTRY.equals(name)
            && e.getSize() > 0
            && e.getSize() <= BaselineProfile.MAX_BYTES) {
          baselineEntry = e;
        }
      }
      dexEntries.sort(Comparator.comparingInt(LazyDexClassProvider::dexOrder));
      for (ZipEntry e : dexEntries) {
        dexNames.add(e.getName());
        dexCrcs.add((int) e.getCrc());
      }

      PackedClassCache packCache = null;
      if (cacheDir != null && !dexCrcs.isEmpty()) {
        String modeSuffix = computeFrames ? "f" : "nf";
        String[] packNames = new String[dexCrcs.size()];
        for (int i = 0; i < dexCrcs.size(); i++) {
          packNames[i] = String.format("%08x-%s.pack", dexCrcs.get(i), modeSuffix);
        }
        String apkKey = dexFingerprint(dexCrcs);
        packCache = new PackedClassCache(cacheDir, translatorKey(computeFrames), apkKey, packNames);
        if (packCache.isComplete() && packCache.allPacksPresent()) {
          Map<String, PackedClassCache.Slice> packedIndex = packCache.buildFlatIndex();
          long initNanos = System.nanoTime() - t0;
          return new LazyDexClassProvider(
              dexCrcs.size(),
              List.of(),
              Map.of(),
              packedIndex,
              Set.of(),
              null,
              fallbackLoader,
              computeFrames,
              packCache,
              List.of(),
              initNanos);
        }
      }

      byte[] baselineBytes = null;
      if (baselineEntry != null) {
        try (InputStream in = zip.getInputStream(baselineEntry)) {
          baselineBytes = in.readAllBytes();
        } catch (IOException ignored) {
        }
      }

      int n = dexEntries.size();
      DexFile[] dexArr = new DexFile[n];
      int workers = n <= 2 ? 1 : Math.min(4, Math.min(n, Runtime.getRuntime().availableProcessors()));
      if (workers <= 1) {
        for (int i = 0; i < n; i++) {
          try (InputStream in = zip.getInputStream(dexEntries.get(i))) {
            dexArr[i] = new DexFile(ByteBuffer.wrap(in.readAllBytes()));
          }
        }
      } else {
        AtomicInteger next = new AtomicInteger();
        IOException[] err = new IOException[1];
        Thread[] threads = new Thread[workers];
        for (int w = 0; w < workers; w++) {
          Thread t =
              new Thread(
                  () -> {
                    int idx;
                    while (err[0] == null && (idx = next.getAndIncrement()) < n) {
                      try (InputStream in = zip.getInputStream(dexEntries.get(idx))) {
                        dexArr[idx] = new DexFile(ByteBuffer.wrap(in.readAllBytes()));
                      } catch (IOException e) {
                        err[0] = e;
                      }
                    }
                  },
                  "aglose-dex-read-" + w);
          t.setDaemon(true);
          threads[w] = t;
          t.start();
        }
        for (Thread t : threads) {
          try {
            t.join();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            break;
          }
        }
        if (err[0] != null) throw err[0];
      }

      List<DexFile> dexes = new ArrayList<>(n);
      for (int i = 0; i < n; i++) dexes.add(dexArr[i]);

      int totalDefs = 0;
      for (DexFile dex : dexes) totalDefs += dex.classDefsSize;
      Map<String, Integer> classIndex = new HashMap<>(totalDefs * 2);
      Set<String> dexInterfaces = new HashSet<>(totalDefs / 4 + 16);
      for (int d = 0; d < dexes.size(); d++) {
        DexFile dex = dexes.get(d);
        for (int i = 0; i < dex.classDefsSize; i++) {
          int def = dex.classDefOffset(i);
          String desc = dex.type(dex.i32(def));
          if (desc.length() > 2 && desc.charAt(0) == 'L') {
            String internal = desc.substring(1, desc.length() - 1);
            if (classIndex.putIfAbsent(internal, (d << 16) | i) == null) {
              int access = dex.i32(def + 4);
              if ((access & ACC_INTERFACE) != 0) {
                dexInterfaces.add(internal);
              }
            }
          }
        }
      }

      ZipFile androidJar =
          (androidJarPath != null && Files.isRegularFile(androidJarPath))
              ? new ZipFile(androidJarPath.toFile())
              : null;

      List<String> seeds = List.of();
      if (packCache != null && !packCache.previousHints().isEmpty()) {
        seeds = packCache.previousHints();
      } else if (baselineBytes != null && !dexes.isEmpty()) {
        seeds = extractBaselineSeeds(baselineBytes, dexes, dexNames, dexCrcs);
      }

      long initNanos = System.nanoTime() - t0;
      return new LazyDexClassProvider(
          dexes.size(),
          dexes,
          classIndex,
          null,
          dexInterfaces,
          androidJar,
          fallbackLoader,
          computeFrames,
          packCache,
          seeds,
          initNanos);
    }
  }

  private static List<String> extractBaselineSeeds(
      byte[] baselineBytes, List<DexFile> dexes, List<String> dexNames, List<Integer> dexCrcs) {
    try {
      List<BaselineProfile.Dex> parsed = BaselineProfile.parse(baselineBytes);
      Set<String> out = new LinkedHashSet<>();
      for (BaselineProfile.Dex pd : parsed) {
        int dexIdx = -1;
        for (int i = 0; i < dexNames.size(); i++) {
          if (dexNames.get(i).equals(pd.name()) && dexCrcs.get(i) == pd.checksum()) {
            dexIdx = i;
            break;
          }
        }
        if (dexIdx < 0) continue;
        DexFile dex = dexes.get(dexIdx);
        for (int typeIdx : pd.classTypes()) {
          if (out.size() >= MAX_PRETRANSLATE) break;
          String desc = dex.type(typeIdx);
          if (desc != null && desc.length() > 2 && desc.charAt(0) == 'L') {
            out.add(desc.substring(1, desc.length() - 1));
          }
        }
      }
      return new ArrayList<>(out);
    } catch (IOException | RuntimeException e) {
      return List.of();
    }
  }

  private void startPretranslate(List<String> seeds) {
    int queued = 0;
    for (String cls : seeds) {
      if (queued >= MAX_PRETRANSLATE) break;
      Integer packed = classIndex.get(cls);
      if (packed == null) continue;
      // If already in the packed disk cache, no need to pre-translate on worker threads.
      if (packCache != null && packCache.get(packed >>> 16, cls) != null) continue;
      pretranslateQueue.add(cls);
      queued++;
    }
    if (queued == 0) return;
    int workers = Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors() - 1));
    workers = Math.min(workers, queued);
    for (int i = 0; i < workers; i++) {
      Thread t =
          new Thread(
              () -> {
                while (!stopPretranslate) {
                  String cls = pretranslateQueue.poll();
                  if (cls == null) break;
                  if (memoryCache.containsKey(cls)) continue;
                  try {
                    if (translateOrFetch(cls, true) != null) {
                      pretranslatedCount.incrementAndGet();
                    }
                  } catch (RuntimeException ignored) {
                    // Main thread will surface any real error if the class is actually needed.
                  }
                }
              },
              "aglose-dex-pretranslate-" + i);
      t.setDaemon(true);
      t.setPriority(Thread.MIN_PRIORITY);
      t.start();
    }
  }

  public void onFirstFrame() {
    stopPretranslate = true;
    pretranslateQueue.clear();
  }

  private static String dexFingerprint(List<Integer> dexCrcs) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      for (int crc : dexCrcs) {
        md.update((byte) (crc >>> 24));
        md.update((byte) (crc >>> 16));
        md.update((byte) (crc >>> 8));
        md.update((byte) crc);
      }
      byte[] d = md.digest();
      StringBuilder sb = new StringBuilder(16);
      for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
      return sb.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static volatile String cachedTranslatorKey;

  private static String translatorKey(boolean computeFrames) {
    String base = cachedTranslatorKey;
    if (base == null) {
      try {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Class<?> c : new Class<?>[] {
              ClassTranslator.class, MethodTranslatorHolder.class, ProhibitedPackages.class
            }) {
          String res = c.getName().replace('.', '/') + ".class";
          try (InputStream in = c.getClassLoader().getResourceAsStream(res)) {
            if (in != null) md.update(in.readAllBytes());
          } catch (IOException ignored) {
          }
        }
        String mtRes = "dev/apksim/dex/MethodTranslator.class";
        try (InputStream in = ClassTranslator.class.getClassLoader().getResourceAsStream(mtRes)) {
          if (in != null) md.update(in.readAllBytes());
        } catch (IOException ignored) {
        }
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
        base = sb.toString();
        cachedTranslatorKey = base;
      } catch (NoSuchAlgorithmException e) {
        base = "v1";
      }
    }
    return base + (computeFrames ? "-f" : "-nf");
  }

  private static final class MethodTranslatorHolder {}

  private static int dexOrder(ZipEntry e) {
    Matcher m = DEX_NAME.matcher(e.getName());
    if (!m.matches()) return Integer.MAX_VALUE;
    String num = m.group(1);
    return num.isEmpty() ? 1 : Integer.parseInt(num);
  }

  public boolean hasClass(String classResName) {
    if (classResName == null || !classResName.endsWith(".class")) return false;
    String internal =
        prohibited.original(classResName.substring(0, classResName.length() - 6));
    return packedIndex != null ? packedIndex.containsKey(internal) : classIndex.containsKey(internal);
  }

  public int totalApkClasses() {
    return packedIndex != null ? packedIndex.size() : classIndex.size();
  }

  public int dexCount() {
    return dexCount;
  }

  public int translatedCount() {
    return translatedCount.get();
  }

  public int pretranslatedCount() {
    return pretranslatedCount.get();
  }

  public int diskCacheHits() {
    return diskCacheHits.get();
  }

  public long initMillis() {
    return initNanos / 1_000_000L;
  }

  public long translateMillis() {
    return translateNanos.get() / 1_000_000L;
  }

  public String statsJson() {
    return "{\"translator\":\"apksim\""
        + ",\"computeFrames\":"
        + computeFrames
        + ",\"dexCount\":"
        + dexCount
        + ",\"totalApkClasses\":"
        + totalApkClasses()
        + ",\"translatedClasses\":"
        + translatedCount.get()
        + ",\"pretranslatedClasses\":"
        + pretranslatedCount.get()
        + ",\"diskCacheHits\":"
        + diskCacheHits.get()
        + ",\"frameFallbacks\":"
        + frameFallbacks.get()
        + ",\"dexInitMs\":"
        + initMillis()
        + ",\"translateMs\":"
        + translateMillis()
        + "}";
  }

  /**
   * Translates every class in the APK in parallel into the configured {@link PackedClassCache} and
   * flushes the resulting {@code .pack} files. Individual translation errors are skipped so a
   * single unusual DEX class never aborts prebuilding.
   */
  int prebuildAll(int threads) {
    if (packedIndex != null) return packedIndex.size();
    if (classIndex.isEmpty()) return 0;
    int workerCount = Math.max(1, Math.min(threads, classIndex.size()));
    ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>(classIndex.keySet());
    AtomicInteger ok = new AtomicInteger();
    Thread[] workers = new Thread[workerCount];
    for (int i = 0; i < workerCount; i++) {
      Thread t =
          new Thread(
              () -> {
                String cls;
                while ((cls = queue.poll()) != null) {
                  try {
                    if (translateOrFetch(cls, true) != null) {
                      ok.incrementAndGet();
                    }
                  } catch (Throwable ignored) {
                    // Skip classes that fail ahead-of-time translation; runtime will surface if used.
                  }
                }
              },
              "aglose-pack-prebuild-" + i);
      t.setDaemon(true);
      workers[i] = t;
      t.start();
    }
    for (Thread w : workers) {
      try {
        w.join();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    flushCache();
    if (packCache != null && ok.get() == classIndex.size()) {
      packCache.markComplete();
    }
    return ok.get();
  }

  public byte[] classBytes(String classResName) {
    if (classResName == null || !classResName.endsWith(".class")) return null;
    String internal =
        prohibited.original(classResName.substring(0, classResName.length() - 6));
    if (packedIndex != null) {
      byte[] cached = memoryCache.get(internal);
      if (cached != null) return cached;
      PackedClassCache.Slice slice = packedIndex.get(internal);
      if (slice == null) return null;
      byte[] bytes = slice.copy();
      diskCacheHits.incrementAndGet();
      memoryCache.putIfAbsent(internal, bytes);
      return bytes;
    }
    if (!classIndex.containsKey(internal)) return null;
    if (packCache != null) {
      packCache.recordLoad(internal);
    }
    return translateOrFetch(internal, false);
  }

  private byte[] translateOrFetch(String internal, boolean speculative) {
    byte[] cached = memoryCache.get(internal);
    if (cached != null) return cached;

    Integer packed = classIndex.get(internal);
    if (packed == null) return null;
    int dexIdx = packed >>> 16;
    int defIdx = packed & 0xffff;

    if (packCache != null) {
      byte[] disk = packCache.get(dexIdx, internal);
      if (disk != null) {
        diskCacheHits.incrementAndGet();
        memoryCache.putIfAbsent(internal, disk);
        return disk;
      }
    }

    CompletableFuture<byte[]> created = new CompletableFuture<>();
    CompletableFuture<byte[]> existingFuture = inFlight.putIfAbsent(internal, created);
    if (existingFuture != null) {
      return existingFuture.join();
    }

    try {
      DexFile[] views = threadDexes.get();
      DexFile dex = views[dexIdx];
      Hierarchy hierarchy =
          (cls, methodName, descriptor) -> {
            Integer p = classIndex.get(cls);
            if (p == null) return null;
            DexFile targetDex = views[p >>> 16];
            int targetDef = p & 0xffff;
            return new Hierarchy.Shape(
                targetDex.superclassOf(targetDef),
                targetDex.interfacesOf(targetDef),
                targetDex.declaresMethod(targetDef, methodName, descriptor));
          };

      long t0 = System.nanoTime();
      byte[] bytes;
      if (computeFrames) {
        Supplier<ClassWriter> framedWriter =
            () ->
                new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
                  @Override
                  protected String getCommonSuperClass(String type1, String type2) {
                    return commonSuperClass(type1, type2, views);
                  }
                };
        try {
          bytes =
              new ClassTranslator(
                      dex, defIdx, this::isInterface, hierarchy, null, false, framedWriter)
                  .translate();
        } catch (RuntimeException e) {
          frameFallbacks.incrementAndGet();
          bytes = new ClassTranslator(dex, defIdx, this::isInterface, hierarchy).translate();
        }
      } else {
        bytes = new ClassTranslator(dex, defIdx, this::isInterface, hierarchy).translate();
      }
      bytes = prohibited.rename(bytes);
      if (!speculative) {
        translateNanos.addAndGet(System.nanoTime() - t0);
      }
      translatedCount.incrementAndGet();

      if (packCache != null) {
        packCache.put(dexIdx, internal, bytes);
      }
      memoryCache.putIfAbsent(internal, bytes);
      created.complete(bytes);
      return bytes;
    } catch (Throwable t) {
      created.completeExceptionally(t);
      throw t;
    } finally {
      inFlight.remove(internal, created);
    }
  }

  boolean isInterface(String internalName) {
    if (classIndex.containsKey(internalName)) {
      return dexInterfaces.contains(internalName);
    }
    return externalHeader(internalName).isInterface;
  }

  private TypeHeader headerOf(String internalName, DexFile[] views) {
    Integer packed = classIndex.get(internalName);
    if (packed != null) {
      DexFile dex = views[packed >>> 16];
      int defIdx = packed & 0xffff;
      String sup = dex.superclassOf(defIdx);
      String[] ifaces = dex.interfacesOf(defIdx);
      return new TypeHeader(
          sup != null ? sup : "java/lang/Object",
          ifaces != null ? ifaces : new String[0],
          dexInterfaces.contains(internalName));
    }
    return externalHeader(internalName);
  }

  private TypeHeader externalHeader(String internalName) {
    return externalHeaders.computeIfAbsent(internalName, this::readExternalHeader);
  }

  private TypeHeader readExternalHeader(String internalName) {
    String res = internalName + ".class";
    if (androidJar != null) {
      ZipEntry entry = androidJar.getEntry(res);
      if (entry != null) {
        try (InputStream in = androidJar.getInputStream(entry)) {
          return parseHeader(in.readAllBytes());
        } catch (IOException ignored) {
        }
      }
    }
    if (fallbackLoader != null) {
      try (InputStream in = fallbackLoader.getResourceAsStream(res)) {
        if (in != null) return parseHeader(in.readAllBytes());
      } catch (IOException ignored) {
      }
    }
    try (InputStream in = ClassLoader.getSystemResourceAsStream(res)) {
      if (in != null) return parseHeader(in.readAllBytes());
    } catch (IOException ignored) {
    }
    return MISSING_HEADER;
  }

  private static TypeHeader parseHeader(byte[] bytes) {
    ClassReader cr = new ClassReader(bytes);
    String sup = cr.getSuperName();
    return new TypeHeader(
        sup != null ? sup : "java/lang/Object",
        cr.getInterfaces(),
        (cr.getAccess() & ACC_INTERFACE) != 0);
  }

  String commonSuperClass(String type1, String type2, DexFile[] views) {
    if (type1.equals(type2)) return type1;
    if ("java/lang/Object".equals(type1) || "java/lang/Object".equals(type2)) {
      return "java/lang/Object";
    }
    if (isAssignableFrom(type1, type2, views, 0)) return type1;
    if (isAssignableFrom(type2, type1, views, 0)) return type2;
    if (headerOf(type1, views).isInterface || headerOf(type2, views).isInterface) {
      return "java/lang/Object";
    }
    Set<String> supers = new HashSet<>();
    String cur = type1;
    for (int depth = 0; cur != null && depth < 64; depth++) {
      supers.add(cur);
      if ("java/lang/Object".equals(cur)) break;
      cur = headerOf(cur, views).superName;
    }
    cur = type2;
    for (int depth = 0; cur != null && depth < 64; depth++) {
      if (supers.contains(cur)) return cur;
      if ("java/lang/Object".equals(cur)) break;
      cur = headerOf(cur, views).superName;
    }
    return "java/lang/Object";
  }

  private boolean isAssignableFrom(String target, String candidate, DexFile[] views, int depth) {
    if (depth > 32) return false;
    if (target.equals(candidate)) return true;
    if ("java/lang/Object".equals(target)) return true;
    if ("java/lang/Object".equals(candidate)) return false;
    TypeHeader h = headerOf(candidate, views);
    if (h == MISSING_HEADER) return false;
    if (h.superName != null && isAssignableFrom(target, h.superName, views, depth + 1)) {
      return true;
    }
    for (String iface : h.interfaces) {
      if (isAssignableFrom(target, iface, views, depth + 1)) return true;
    }
    return false;
  }

  public void flushCache() {
    if (packCache != null) {
      packCache.flush();
    }
  }

  @Override
  public void close() throws IOException {
    stopPretranslate = true;
    pretranslateQueue.clear();
    flushCache();
    if (androidJar != null) {
      androidJar.close();
    }
  }
}
