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
 * Packed per-DEX class cache and load-hint persistence inspired by
 * aglose/apksim's ClassCache.java.
 */
package ee.schimke.composeai.simulator.aglose;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Stores translated JVM class bytes in one packed file per DEX CRC ({@code <crc>.pack}) and
 * persists the ordered list of classes loaded during startup ({@code <apkKey>.classes}) so the next
 * launch can read them in one sequential pass instead of thousands of small files.
 *
 * <p>Format v2 places all class payloads first and a contiguous index table at the end, and reads
 * packs via {@link FileChannel#map} in parallel so opening a large prebuilt pack only touches the
 * compact index pages and never pages in or allocates heap for unused classes. Format v1 remains
 * readable for existing caches.
 */
final class PackedClassCache {

  private static final int MAGIC = 0x41504B43; // "APKC"
  private static final int VERSION_V1 = 1;
  private static final int VERSION_V2 = 2;
  private static final int MAX_HINTS = 8192;

  record Slice(ByteBuffer buf, int offset, int length) {
    byte[] copy() {
      byte[] out = new byte[length];
      buf.get(offset, out, 0, length);
      return out;
    }
  }

  private final Path dir;
  private final String[] packNames;
  private final Map<String, Slice>[] existing;
  private final boolean[] present;
  private final ConcurrentHashMap<String, byte[]>[] fresh;
  private final Path hintFile;
  private final Path completeFile;
  private final List<String> previousHints;
  private final Set<String> recordedHints = Collections.synchronizedSet(new LinkedHashSet<>());
  private final AtomicBoolean flushed = new AtomicBoolean();

  @SuppressWarnings("unchecked")
  PackedClassCache(Path rootDir, String translatorKey, String apkKey, String[] packNames) {
    this.dir = rootDir.resolve(translatorKey);
    this.packNames = packNames;
    this.existing = new Map[packNames.length];
    this.present = new boolean[packNames.length];
    this.fresh = new ConcurrentHashMap[packNames.length];
    for (int i = 0; i < packNames.length; i++) {
      this.fresh[i] = new ConcurrentHashMap<>();
    }
    loadPacksParallel();
    this.hintFile =
        (apkKey != null && !apkKey.isEmpty()) ? this.dir.resolve(apkKey + ".classes") : null;
    this.completeFile =
        (apkKey != null && !apkKey.isEmpty()) ? this.dir.resolve(apkKey + ".complete") : null;
    this.previousHints = readHints(this.hintFile);
  }

  boolean isComplete() {
    return completeFile != null && Files.isRegularFile(completeFile);
  }

  void markComplete() {
    if (completeFile == null) return;
    try {
      Files.createDirectories(dir);
      Path tmp = Files.createTempFile(dir, ".complete-", ".tmp");
      Files.writeString(tmp, "ok\n", StandardCharsets.UTF_8);
      try {
        Files.move(tmp, completeFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (Exception ignored) {
        Files.move(tmp, completeFile, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException ignored) {
    }
  }

  private void loadPacksParallel() {
    int count = packNames.length;
    if (count == 0) return;
    int workers = count <= 2 ? 1 : Math.min(4, Math.min(count, Runtime.getRuntime().availableProcessors()));
    if (workers <= 1) {
      for (int i = 0; i < count; i++) {
        loadOne(i);
      }
      return;
    }
    java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
    Thread[] threads = new Thread[workers];
    for (int w = 0; w < workers; w++) {
      Thread t =
          new Thread(
              () -> {
                int idx;
                while ((idx = next.getAndIncrement()) < count) {
                  loadOne(idx);
                }
              },
              "aglose-pack-read-" + w);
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
    for (int i = 0; i < count; i++) {
      if (existing[i] == null) existing[i] = Map.of();
    }
  }

  private void loadOne(int i) {
    Map<String, Slice> map = readPack(dir.resolve(packNames[i]));
    if (map != null) {
      existing[i] = map;
      present[i] = true;
    } else {
      existing[i] = Map.of();
      present[i] = false;
    }
  }

  boolean allPacksPresent() {
    if (present.length == 0) return false;
    for (boolean p : present) {
      if (!p) return false;
    }
    return true;
  }

  /** Merges all per-DEX pack maps into a single lookup table (first DEX wins on duplicates). */
  Map<String, Slice> buildFlatIndex() {
    int total = 0;
    for (Map<String, Slice> m : existing) total += m.size();
    Map<String, Slice> flat = new HashMap<>(Math.max(16, (int) (total / 0.75f) + 1));
    for (Map<String, Slice> m : existing) {
      for (Map.Entry<String, Slice> e : m.entrySet()) {
        flat.putIfAbsent(e.getKey(), e.getValue());
      }
    }
    return flat;
  }

  List<String> previousHints() {
    return previousHints;
  }

  void recordLoad(String internalName) {
    if (recordedHints.size() < MAX_HINTS) {
      recordedHints.add(internalName);
    }
  }

  byte[] get(int dexIdx, String internalName) {
    if (dexIdx < 0 || dexIdx >= existing.length) return null;
    Slice slice = existing[dexIdx].get(internalName);
    return slice != null ? slice.copy() : null;
  }

  void put(int dexIdx, String internalName, byte[] bytes) {
    if (dexIdx < 0 || dexIdx >= fresh.length || bytes == null) return;
    fresh[dexIdx].putIfAbsent(internalName, bytes);
  }

  void flush() {
    if (!flushed.compareAndSet(false, true)) return;
    boolean anyFresh = false;
    for (ConcurrentHashMap<String, byte[]> map : fresh) {
      if (!map.isEmpty()) {
        anyFresh = true;
        break;
      }
    }
    boolean hintsChanged = false;
    List<String> newHints = null;
    if (hintFile != null && !recordedHints.isEmpty()) {
      synchronized (recordedHints) {
        if (!recordedHints.equals(new LinkedHashSet<>(previousHints))) {
          newHints = new ArrayList<>(recordedHints);
          hintsChanged = true;
        }
      }
    }
    if (!anyFresh && !hintsChanged) return;
    try {
      Files.createDirectories(dir);
    } catch (IOException ignored) {
      return;
    }
    for (int i = 0; i < packNames.length; i++) {
      if (fresh[i].isEmpty()) continue;
      writePack(dir.resolve(packNames[i]), existing[i], fresh[i]);
    }
    if (hintsChanged && newHints != null) {
      writeHints(hintFile, newHints);
    }
  }

  /**
   * Reads a v1 or v2 pack file using a read-only memory map (falling back to heap read if needed).
   * Returns {@code null} if the file does not exist or is corrupt.
   */
  private static Map<String, Slice> readPack(Path file) {
    if (!Files.isRegularFile(file)) return null;
    try {
      long sizeLong = Files.size(file);
      if (sizeLong < 12 || sizeLong > Integer.MAX_VALUE) return null;
      int size = (int) sizeLong;
      ByteBuffer buf;
      try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
        buf = ch.map(FileChannel.MapMode.READ_ONLY, 0, size);
      } catch (IOException | UnsupportedOperationException e) {
        buf = ByteBuffer.wrap(Files.readAllBytes(file));
      }
      int magic = buf.getInt(0);
      int version = buf.getInt(4);
      int count = buf.getInt(8);
      if (magic != MAGIC || count < 0 || count > 200_000) return null;
      if (version == VERSION_V2) {
        return readPackV2(buf, size, count);
      }
      if (version == VERSION_V1) {
        return readPackV1(buf, size, count);
      }
      return null;
    } catch (IOException e) {
      return null;
    }
  }

  private static Map<String, Slice> readPackV2(ByteBuffer buf, int size, int count) {
    if (size < 16) return null;
    int indexOffset = buf.getInt(12);
    if (indexOffset < 16 || indexOffset > size) return null;
    int indexLen = size - indexOffset;
    byte[] indexBytes = new byte[indexLen];
    buf.get(indexOffset, indexBytes, 0, indexLen);
    ByteBuffer idx = ByteBuffer.wrap(indexBytes);
    Map<String, Slice> map = new HashMap<>(Math.max(16, (int) (count / 0.75f) + 1));
    for (int i = 0; i < count; i++) {
      if (idx.remaining() < 2) return null;
      int nameLen = idx.getShort() & 0xffff;
      if (idx.remaining() < nameLen + 8) return null;
      String name = new String(indexBytes, idx.position(), nameLen, StandardCharsets.UTF_8);
      idx.position(idx.position() + nameLen);
      int dataOff = idx.getInt();
      int dataLen = idx.getInt();
      if (dataOff < 16 || dataLen < 0 || dataOff > indexOffset || dataLen > indexOffset - dataOff) {
        return null;
      }
      map.put(name, new Slice(buf, dataOff, dataLen));
    }
    return map;
  }

  private static Map<String, Slice> readPackV1(ByteBuffer buf, int size, int count) {
    Map<String, Slice> map = new HashMap<>(Math.max(16, (int) (count / 0.75f) + 1));
    int pos = 12;
    byte[] nameScratch = new byte[256];
    for (int i = 0; i < count; i++) {
      if (size - pos < 2) return null;
      int nameLen = buf.getShort(pos) & 0xffff;
      pos += 2;
      if (size - pos < 4 || nameLen > size - pos - 4) return null;
      if (nameLen > nameScratch.length) nameScratch = new byte[nameLen];
      buf.get(pos, nameScratch, 0, nameLen);
      String name = new String(nameScratch, 0, nameLen, StandardCharsets.UTF_8);
      pos += nameLen;
      int byteLen = buf.getInt(pos);
      pos += 4;
      if (byteLen < 0 || byteLen > size - pos) return null;
      map.put(name, new Slice(buf, pos, byteLen));
      pos += byteLen;
    }
    return map;
  }

  private static void writePack(
      Path target, Map<String, Slice> oldEntries, Map<String, byte[]> newEntries) {
    Map<String, Object> merged = new LinkedHashMap<>(oldEntries.size() + newEntries.size());
    merged.putAll(oldEntries);
    merged.putAll(newEntries);
    // Compute indexOffset: 16-byte header + sum of all class payload lengths.
    long payloadBytes = 0;
    for (Object val : merged.values()) {
      if (val instanceof byte[] b) payloadBytes += b.length;
      else if (val instanceof Slice s) payloadBytes += s.length;
    }
    long indexOffsetLong = 16L + payloadBytes;
    if (indexOffsetLong > Integer.MAX_VALUE) return;
    int indexOffset = (int) indexOffsetLong;

    Path tmp = null;
    try {
      tmp = Files.createTempFile(target.getParent(), ".pack-", ".tmp");
      try (DataOutputStream out =
          new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp), 65536))) {
        out.writeInt(MAGIC);
        out.writeInt(VERSION_V2);
        out.writeInt(merged.size());
        out.writeInt(indexOffset);
        int[] offsets = new int[merged.size()];
        int[] lengths = new int[merged.size()];
        int curOff = 16;
        int idx = 0;
        for (Object val : merged.values()) {
          offsets[idx] = curOff;
          if (val instanceof byte[] b) {
            lengths[idx] = b.length;
            out.write(b);
            curOff += b.length;
          } else if (val instanceof Slice s) {
            byte[] copy = s.copy();
            lengths[idx] = copy.length;
            out.write(copy);
            curOff += copy.length;
          }
          idx++;
        }
        idx = 0;
        for (String key : merged.keySet()) {
          byte[] nameBytes = key.getBytes(StandardCharsets.UTF_8);
          out.writeShort(nameBytes.length);
          out.write(nameBytes);
          out.writeInt(offsets[idx]);
          out.writeInt(lengths[idx]);
          idx++;
        }
      }
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException ignored) {
      if (tmp != null) {
        try {
          Files.deleteIfExists(tmp);
        } catch (IOException ignored2) {
        }
      }
    }
  }

  private static List<String> readHints(Path file) {
    if (file == null || !Files.isRegularFile(file)) return List.of();
    try {
      List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
      List<String> out = new ArrayList<>(Math.min(lines.size(), MAX_HINTS));
      for (String line : lines) {
        String trimmed = line.trim();
        if (!trimmed.isEmpty()) {
          out.add(trimmed);
          if (out.size() >= MAX_HINTS) break;
        }
      }
      return out;
    } catch (IOException e) {
      return List.of();
    }
  }

  private static void writeHints(Path target, List<String> hints) {
    Path tmp = null;
    try {
      tmp = Files.createTempFile(target.getParent(), ".hints-", ".tmp");
      Files.write(tmp, hints, StandardCharsets.UTF_8);
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException ignored) {
      if (tmp != null) {
        try {
          Files.deleteIfExists(tmp);
        } catch (IOException ignored2) {
        }
      }
    }
  }
}
