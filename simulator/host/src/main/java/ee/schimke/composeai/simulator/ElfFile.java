package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What a 64-bit ELF library needs and gives, read from its dynamic segment as a linker does: a
 * release library may have no section headers.
 */
final class ElfFile {
  /** {@code DT_NEEDED}: the libraries it links, by file name. */
  final List<String> needed = new ArrayList<>();

  /** The symbols it imports and cannot do without (weak ones may stay unresolved). */
  final List<String> imports = new ArrayList<>();

  /** The symbols it defines for others. */
  final Set<String> exports = new HashSet<>();

  private final ByteBuffer elf;
  private final List<long[]> loads = new ArrayList<>(); // {vaddr, offset, filesz}

  private ElfFile(ByteBuffer elf) throws IOException {
    this.elf = elf;
    try {
      parse();
    } catch (IndexOutOfBoundsException e) {
      throw new IOException("a damaged ELF file", e);
    }
  }

  /** [file]'s, or null when it is no 64-bit little-endian ELF file. */
  static ElfFile read(File file) throws IOException {
    try (RandomAccessFile raf = new RandomAccessFile(file, "r");
        FileChannel channel = raf.getChannel()) {
      ByteBuffer elf =
          channel
              .map(FileChannel.MapMode.READ_ONLY, 0, channel.size())
              .order(ByteOrder.LITTLE_ENDIAN);
      if (elf.limit() < 64 || elf.getInt(0) != 0x464c457f || elf.get(4) != 2 || elf.get(5) != 1) {
        return null;
      }
      return new ElfFile(elf);
    }
  }

  private void parse() throws IOException {
    long headers = elf.getLong(0x20);
    int size = elf.getShort(0x36) & 0xffff;
    int count = elf.getShort(0x38) & 0xffff;
    long dynamic = -1;
    for (int i = 0; i < count; i++) {
      int at = index(headers + (long) i * size);
      int type = elf.getInt(at);
      if (type == 1) {
        loads.add(new long[] {elf.getLong(at + 16), elf.getLong(at + 8), elf.getLong(at + 32)});
      }
      if (type == 2) dynamic = elf.getLong(at + 8);
    }
    if (dynamic < 0) return;
    long strings = -1;
    long symbols = -1;
    long hash = -1;
    long gnuHash = -1;
    List<Long> libraries = new ArrayList<>();
    for (int at = index(dynamic); elf.getLong(at) != 0; at += 16) {
      long value = elf.getLong(at + 8);
      switch ((int) elf.getLong(at)) {
        case 1 -> libraries.add(value);
        case 4 -> hash = value;
        case 5 -> strings = offset(value);
        case 6 -> symbols = offset(value);
        case 0x6ffffef5 -> gnuHash = value;
        default -> {}
      }
    }
    if (strings < 0) return;
    for (long name : libraries) needed.add(string(strings + name));
    if (symbols < 0) return;
    long total =
        hash >= 0 ? elf.getInt(index(offset(hash)) + 4) & 0xffffffffL : hashed(offset(gnuHash));
    for (long i = 1; i < total; i++) {
      int at = index(symbols + i * 24);
      int binding = (elf.get(at + 4) & 0xff) >> 4;
      if (binding == 0) continue; // STB_LOCAL
      boolean defined = elf.getShort(at + 6) != 0;
      if (!defined && binding == 2) continue; // STB_WEAK
      String name = string(strings + (elf.getInt(at) & 0xffffffffL));
      if (name.isEmpty()) continue;
      if (defined) exports.add(name);
      else imports.add(name);
    }
  }

  /** How many symbols a {@code DT_GNU_HASH} table's library has: one past the last chain's end. */
  private long hashed(long table) throws IOException {
    int at = index(table);
    long buckets = elf.getInt(at) & 0xffffffffL;
    long first = elf.getInt(at + 4) & 0xffffffffL;
    long bloom = elf.getInt(at + 8) & 0xffffffffL;
    long bucketsAt = table + 16 + bloom * 8;
    long chainsAt = bucketsAt + buckets * 4;
    long last = 0;
    for (long i = 0; i < buckets; i++) {
      last = Math.max(last, elf.getInt(index(bucketsAt + i * 4)) & 0xffffffffL);
    }
    if (last < first) return first; // nothing exported; what comes before is imported
    while ((elf.getInt(index(chainsAt + (last - first) * 4)) & 1) == 0) last++;
    return last + 1;
  }

  private long offset(long address) throws IOException {
    for (long[] load : loads) {
      if (address >= load[0] && address < load[0] + load[2]) return load[1] + address - load[0];
    }
    throw new IOException("a damaged ELF file: nothing at address " + Long.toHexString(address));
  }

  private int index(long offset) throws IOException {
    if (offset < 0 || offset >= elf.limit()) throw new IOException("a damaged ELF file");
    return (int) offset;
  }

  private String string(long offset) throws IOException {
    int start = index(offset);
    int end = start;
    while (elf.get(end) != 0) end++;
    byte[] bytes = new byte[end - start];
    elf.get(start, bytes);
    return new String(bytes, StandardCharsets.UTF_8);
  }
}
