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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
 * launch can pre-translate or read them in one sequential read instead of thousands of small files.
 */
final class PackedClassCache {

  private static final int MAGIC = 0x41504B43; // "APKC"
  private static final int VERSION = 1;
  private static final int MAX_HINTS = 8192;

  private record Slice(byte[] data, int offset, int length) {
    byte[] copy() {
      byte[] out = new byte[length];
      System.arraycopy(data, offset, out, 0, length);
      return out;
    }
  }

  private final Path dir;
  private final String[] packNames;
  private final Map<String, Slice>[] existing;
  private final ConcurrentHashMap<String, byte[]>[] fresh;
  private final Path hintFile;
  private final List<String> previousHints;
  private final Set<String> recordedHints = Collections.synchronizedSet(new LinkedHashSet<>());
  private final AtomicBoolean flushed = new AtomicBoolean();

  @SuppressWarnings("unchecked")
  PackedClassCache(Path rootDir, String translatorKey, String apkKey, String[] packNames) {
    this.dir = rootDir.resolve(translatorKey);
    this.packNames = packNames;
    this.existing = new Map[packNames.length];
    this.fresh = new ConcurrentHashMap[packNames.length];
    for (int i = 0; i < packNames.length; i++) {
      this.fresh[i] = new ConcurrentHashMap<>();
      this.existing[i] = readPack(this.dir.resolve(packNames[i]));
    }
    this.hintFile = (apkKey != null && !apkKey.isEmpty()) ? this.dir.resolve(apkKey + ".classes") : null;
    this.previousHints = readHints(this.hintFile);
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

  private static Map<String, Slice> readPack(Path file) {
    if (!Files.isRegularFile(file)) return Map.of();
    try {
      byte[] data = Files.readAllBytes(file);
      if (data.length < 12) return Map.of();
      ByteBuffer buf = ByteBuffer.wrap(data);
      if (buf.getInt() != MAGIC || buf.getInt() != VERSION) return Map.of();
      int count = buf.getInt();
      if (count < 0 || count > 200_000) return Map.of();
      Map<String, Slice> map = new HashMap<>(count * 2);
      for (int i = 0; i < count; i++) {
        if (buf.remaining() < 2) return Map.of();
        int nameLen = buf.getShort() & 0xffff;
        if (buf.remaining() < nameLen + 4) return Map.of();
        String name = new String(data, buf.position(), nameLen, StandardCharsets.UTF_8);
        buf.position(buf.position() + nameLen);
        int byteLen = buf.getInt();
        if (byteLen < 0 || buf.remaining() < byteLen) return Map.of();
        int off = buf.position();
        buf.position(off + byteLen);
        map.put(name, new Slice(data, off, byteLen));
      }
      return map;
    } catch (IOException e) {
      return Map.of();
    }
  }

  private static void writePack(
      Path target, Map<String, Slice> oldEntries, Map<String, byte[]> newEntries) {
    Map<String, Object> merged = new LinkedHashMap<>(oldEntries.size() + newEntries.size());
    merged.putAll(oldEntries);
    merged.putAll(newEntries);
    Path tmp = null;
    try {
      tmp = Files.createTempFile(target.getParent(), ".pack-", ".tmp");
      try (DataOutputStream out =
          new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp), 65536))) {
        out.writeInt(MAGIC);
        out.writeInt(VERSION);
        out.writeInt(merged.size());
        for (Map.Entry<String, Object> e : merged.entrySet()) {
          byte[] nameBytes = e.getKey().getBytes(StandardCharsets.UTF_8);
          out.writeShort(nameBytes.length);
          out.write(nameBytes);
          Object val = e.getValue();
          if (val instanceof byte[] b) {
            out.writeInt(b.length);
            out.write(b);
          } else if (val instanceof Slice s) {
            out.writeInt(s.length);
            out.write(s.data, s.offset, s.length);
          }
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
      List<String> out = new ArrayList<>(lines.size());
      for (String line : lines) {
        String trimmed = line.trim();
        if (!trimmed.isEmpty()) out.add(trimmed);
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
