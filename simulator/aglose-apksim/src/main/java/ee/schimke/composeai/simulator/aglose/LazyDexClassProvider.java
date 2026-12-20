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
 * On-demand DEX -> JVM class provider
 * backed by the adapted aglose/apksim DEX translator.
 */
package ee.schimke.composeai.simulator.aglose;

import dev.apksim.dex.ClassTranslator;
import dev.apksim.dex.DexFile;
import dev.apksim.dex.Hierarchy;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
 * <p>Opt-in via {@code -Dcomposeai.simulator.dexTranslator=apksim}.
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

  private static final Pattern DEX_NAME = Pattern.compile("classes(\\d*)\\.dex");
  private static final int ACC_INTERFACE = Opcodes.ACC_INTERFACE;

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
    return Boolean.parseBoolean(config(COMPUTE_FRAMES_PROPERTY, COMPUTE_FRAMES_ENV, "true"));
  }

  private record TypeHeader(String superName, String[] interfaces, boolean isInterface) {}

  private static final TypeHeader MISSING_HEADER = new TypeHeader("java/lang/Object", new String[0], false);

  private final List<DexFile> dexes;
  private final ThreadLocal<DexFile[]> threadDexes;
  private final Map<String, Integer> classIndex;
  private final Set<String> dexInterfaces;
  private final ZipFile androidJar;
  private final ClassLoader fallbackLoader;
  private final boolean computeFrames;
  private final Path cacheDir;

  private final Map<String, byte[]> memoryCache = new ConcurrentHashMap<>();
  private final Map<String, TypeHeader> externalHeaders = new ConcurrentHashMap<>();

  private final long initNanos;
  private final AtomicInteger translatedCount = new AtomicInteger();
  private final AtomicInteger diskCacheHits = new AtomicInteger();
  private final AtomicInteger frameFallbacks = new AtomicInteger();
  private final AtomicLong translateNanos = new AtomicLong();

  private LazyDexClassProvider(
      List<DexFile> dexes,
      Map<String, Integer> classIndex,
      Set<String> dexInterfaces,
      ZipFile androidJar,
      ClassLoader fallbackLoader,
      boolean computeFrames,
      Path cacheDir,
      long initNanos) {
    this.dexes = dexes;
    this.classIndex = classIndex;
    this.dexInterfaces = dexInterfaces;
    this.androidJar = androidJar;
    this.fallbackLoader = fallbackLoader;
    this.computeFrames = computeFrames;
    this.cacheDir = cacheDir;
    this.initNanos = initNanos;
    this.threadDexes =
        ThreadLocal.withInitial(
            () -> {
              DexFile[] copies = new DexFile[dexes.size()];
              for (int i = 0; i < dexes.size(); i++) {
                copies[i] = dexes.get(i).view();
              }
              return copies;
            });
  }

  public static LazyDexClassProvider open(Path apk, ClassLoader fallbackLoader) throws IOException {
    String androidJarProp = System.getProperty(ANDROID_JAR_PROPERTY);
    Path androidJarPath =
        (androidJarProp != null && !androidJarProp.isBlank()) ? Path.of(androidJarProp) : null;
    String cacheDirVal = config(CACHE_DIR_PROPERTY, CACHE_DIR_ENV, null);
    Path cacheDirPath = cacheDirVal != null ? Path.of(cacheDirVal) : null;
    return open(apk, androidJarPath, fallbackLoader, computeFramesEnabled(), cacheDirPath);
  }

  public static LazyDexClassProvider open(
      Path apk,
      Path androidJarPath,
      ClassLoader fallbackLoader,
      boolean computeFrames,
      Path cacheDir)
      throws IOException {
    long t0 = System.nanoTime();
    List<DexFile> dexes = new ArrayList<>();
    try (ZipFile zip = new ZipFile(apk.toFile())) {
      List<ZipEntry> dexEntries = new ArrayList<>();
      Enumeration<? extends ZipEntry> entries = zip.entries();
      while (entries.hasMoreElements()) {
        ZipEntry e = entries.nextElement();
        if (DEX_NAME.matcher(e.getName()).matches()) {
          dexEntries.add(e);
        }
      }
      dexEntries.sort(Comparator.comparingInt(LazyDexClassProvider::dexOrder));
      for (ZipEntry e : dexEntries) {
        try (InputStream in = zip.getInputStream(e)) {
          byte[] bytes = in.readAllBytes();
          dexes.add(new DexFile(ByteBuffer.wrap(bytes)));
        }
      }
    }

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
    if (cacheDir != null) {
      Files.createDirectories(cacheDir);
    }
    long initNanos = System.nanoTime() - t0;
    return new LazyDexClassProvider(
        dexes, classIndex, dexInterfaces, androidJar, fallbackLoader, computeFrames, cacheDir, initNanos);
  }

  private static int dexOrder(ZipEntry e) {
    Matcher m = DEX_NAME.matcher(e.getName());
    if (!m.matches()) return Integer.MAX_VALUE;
    String num = m.group(1);
    return num.isEmpty() ? 1 : Integer.parseInt(num);
  }

  public boolean hasClass(String classResName) {
    if (classResName == null || !classResName.endsWith(".class")) return false;
    String internal = classResName.substring(0, classResName.length() - 6);
    return classIndex.containsKey(internal);
  }

  public int totalApkClasses() {
    return classIndex.size();
  }

  public int dexCount() {
    return dexes.size();
  }

  public int translatedCount() {
    return translatedCount.get();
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
        + dexes.size()
        + ",\"totalApkClasses\":"
        + classIndex.size()
        + ",\"translatedClasses\":"
        + translatedCount.get()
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

  public byte[] classBytes(String classResName) {
    if (classResName == null || !classResName.endsWith(".class")) return null;
    String internal = classResName.substring(0, classResName.length() - 6);
    Integer packed = classIndex.get(internal);
    if (packed == null) return null;

    byte[] cached = memoryCache.get(internal);
    if (cached != null) return cached;

    if (cacheDir != null) {
      byte[] disk = readDiskCache(internal);
      if (disk != null) {
        diskCacheHits.incrementAndGet();
        memoryCache.putIfAbsent(internal, disk);
        return disk;
      }
    }

    int dexIdx = packed >>> 16;
    int defIdx = packed & 0xffff;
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
            new ClassTranslator(dex, defIdx, this::isInterface, hierarchy, null, false, framedWriter)
                .translate();
      } catch (RuntimeException e) {
        frameFallbacks.incrementAndGet();
        bytes = new ClassTranslator(dex, defIdx, this::isInterface, hierarchy).translate();
      }
    } else {
      bytes = new ClassTranslator(dex, defIdx, this::isInterface, hierarchy).translate();
    }
    translateNanos.addAndGet(System.nanoTime() - t0);
    translatedCount.incrementAndGet();

    if (cacheDir != null) {
      writeDiskCache(internal, bytes);
    }
    memoryCache.putIfAbsent(internal, bytes);
    return bytes;
  }

  private Path cacheFile(String internal) {
    return cacheDir.resolve(internal + ".class");
  }

  private byte[] readDiskCache(String internal) {
    Path file = cacheFile(internal);
    if (!Files.isRegularFile(file)) return null;
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      return null;
    }
  }

  private void writeDiskCache(String internal, byte[] bytes) {
    Path file = cacheFile(internal);
    try {
      Path parent = file.getParent();
      if (parent != null) Files.createDirectories(parent);
      Path tmp = Files.createTempFile(parent, ".cls-", ".tmp");
      Files.write(tmp, bytes);
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException ignored) {
      // Best-effort cache write.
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

  @Override
  public void close() throws IOException {
    if (androidJar != null) {
      androidJar.close();
    }
  }
}
