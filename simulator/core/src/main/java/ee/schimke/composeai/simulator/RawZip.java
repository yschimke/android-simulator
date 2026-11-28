package ee.schimke.composeai.simulator;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipException;

/**
 * Zip reading and writing that copies an entry as it is stored, compressed bytes and all, so a jar
 * rebuilt mostly from an earlier one deflates only what is new. {@link java.util.zip.ZipOutputStream}
 * cannot: every entry written through it is deflated again.
 *
 * <p>Writes zip64 records once a jar has more than 65,535 entries (an app's converted classes
 * reach that), and every entry with a fixed time, so the same entries make the same jar.
 */
final class RawZip {
  private RawZip() {}

  private static final int LOCAL = 0x04034b50;
  private static final int CENTRAL = 0x02014b50;
  private static final int END = 0x06054b50;
  private static final int END64 = 0x06064b50;
  private static final int LOCATOR64 = 0x07064b50;
  private static final int UTF8 = 0x800;
  /** 1980-01-01 00:00, the earliest DOS time. */
  private static final int DOS_TIME = (1 << 21) | (1 << 16);

  static final int STORED = 0;
  static final int DEFLATED = 8;

  /** An entry as the central directory has it. */
  static final class Entry {
    final String name;
    final int method;
    final long crc;
    final long compressedSize;
    final long size;
    final long offset;

    Entry(String name, int method, long crc, long compressedSize, long size, long offset) {
      this.name = name;
      this.method = method;
      this.crc = crc;
      this.compressedSize = compressedSize;
      this.size = size;
      this.offset = offset;
    }
  }

  /** A zip's central directory, and its entries' stored bytes. */
  static final class Reader implements Closeable {
    private final FileChannel channel;
    private final Map<String, Entry> entries = new HashMap<>();

    Reader(Path path) throws IOException {
      channel = FileChannel.open(path, StandardOpenOption.READ);
      try {
        readCentralDirectory();
      } catch (IOException | RuntimeException e) {
        channel.close();
        throw e;
      }
    }

    Entry get(String name) {
      return entries.get(name);
    }

    /** [entry]'s bytes as stored: deflated, unless its method is {@link #STORED}. */
    byte[] stored(Entry entry) throws IOException {
      ByteBuffer local = read(entry.offset, 30);
      if (local.getInt(0) != LOCAL) throw new ZipException("no local header for " + entry.name);
      int nameLength = Short.toUnsignedInt(local.getShort(26));
      int extraLength = Short.toUnsignedInt(local.getShort(28));
      if (entry.compressedSize > Integer.MAX_VALUE - 16) {
        throw new ZipException(entry.name + " is too large");
      }
      return read(entry.offset + 30 + nameLength + extraLength, (int) entry.compressedSize).array();
    }

    private ByteBuffer read(long position, int length) throws IOException {
      ByteBuffer buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
      while (buffer.hasRemaining()) {
        if (channel.read(buffer, position + buffer.position()) < 0) throw new EOFException();
      }
      return buffer.flip();
    }

    private void readCentralDirectory() throws IOException {
      long size = channel.size();
      int tail = (int) Math.min(size, 22 + 0xFFFF);
      ByteBuffer end = read(size - tail, tail);
      int at = -1;
      for (int i = tail - 22; i >= 0; i--) {
        if (end.getInt(i) == END) {
          at = i;
          break;
        }
      }
      if (at < 0) throw new ZipException("not a zip: no end of central directory");
      long count = Short.toUnsignedInt(end.getShort(at + 10));
      long directorySize = Integer.toUnsignedLong(end.getInt(at + 12));
      long directoryOffset = Integer.toUnsignedLong(end.getInt(at + 16));
      long endPosition = size - tail + at;
      if (endPosition >= 20) {
        ByteBuffer locator = read(endPosition - 20, 20);
        if (locator.getInt(0) == LOCATOR64) {
          ByteBuffer end64 = read(locator.getLong(8), 56);
          if (end64.getInt(0) != END64) throw new ZipException("bad zip64 end record");
          count = end64.getLong(32);
          directorySize = end64.getLong(40);
          directoryOffset = end64.getLong(48);
        }
      }
      if (directorySize > Integer.MAX_VALUE) throw new ZipException("central directory too large");
      ByteBuffer directory = read(directoryOffset, (int) directorySize);
      int p = 0;
      for (long n = 0; n < count; n++) {
        if (directory.getInt(p) != CENTRAL) throw new ZipException("bad central directory");
        int method = Short.toUnsignedInt(directory.getShort(p + 10));
        long crc = Integer.toUnsignedLong(directory.getInt(p + 16));
        long compressed = Integer.toUnsignedLong(directory.getInt(p + 20));
        long uncompressed = Integer.toUnsignedLong(directory.getInt(p + 24));
        int nameLength = Short.toUnsignedInt(directory.getShort(p + 28));
        int extraLength = Short.toUnsignedInt(directory.getShort(p + 30));
        int commentLength = Short.toUnsignedInt(directory.getShort(p + 32));
        long offset = Integer.toUnsignedLong(directory.getInt(p + 42));
        byte[] nameBytes = new byte[nameLength];
        directory.get(p + 46, nameBytes);
        // Zip64: the fields at their maximum are in the extra field, in this order.
        int extra = p + 46 + nameLength;
        int extraEnd = extra + extraLength;
        while (extra + 4 <= extraEnd) {
          int id = Short.toUnsignedInt(directory.getShort(extra));
          int length = Short.toUnsignedInt(directory.getShort(extra + 2));
          if (id == 1) {
            int q = extra + 4;
            if (uncompressed == 0xFFFFFFFFL) {
              uncompressed = directory.getLong(q);
              q += 8;
            }
            if (compressed == 0xFFFFFFFFL) {
              compressed = directory.getLong(q);
              q += 8;
            }
            if (offset == 0xFFFFFFFFL) offset = directory.getLong(q);
          }
          extra += 4 + length;
        }
        String name = new String(nameBytes, StandardCharsets.UTF_8);
        entries.putIfAbsent(name, new Entry(name, method, crc, compressed, uncompressed, offset));
        p += 46 + nameLength + extraLength + commentLength;
      }
    }

    @Override
    public void close() throws IOException {
      channel.close();
    }
  }

  /** Writes a zip: entries deflated (or stored, at level 0) here, or copied as they were stored. */
  static final class Writer implements Closeable {
    private final OutputStream out;
    private final Deflater deflater;
    private final List<Entry> written = new ArrayList<>();
    private final CRC32 crc = new CRC32();
    private final byte[] buffer = new byte[64 * 1024];
    private long position;

    /** [level] is {@link Deflater}'s; 0 stores entries. */
    Writer(Path path, int level) throws IOException {
      out = new BufferedOutputStream(Files.newOutputStream(path), 1 << 16);
      deflater = level == 0 ? null : new Deflater(level, true);
    }

    /** [name] with [data], compressed as this writer's level says. */
    void add(String name, byte[] data) throws IOException {
      crc.reset();
      crc.update(data);
      if (deflater == null) {
        write(name, STORED, crc.getValue(), data, data.length, data.length);
        return;
      }
      deflater.reset();
      deflater.setInput(data);
      deflater.finish();
      ByteArrayOutputStream compressed = new ByteArrayOutputStream(data.length / 2 + 64);
      while (!deflater.finished()) {
        int n = deflater.deflate(buffer);
        compressed.write(buffer, 0, n);
      }
      byte[] bytes = compressed.toByteArray();
      write(name, DEFLATED, crc.getValue(), bytes, bytes.length, data.length);
    }

    /** [entry] of [from] as it is stored there, under [name]. */
    void copy(Reader from, Entry entry, String name) throws IOException {
      byte[] bytes = from.stored(entry);
      write(name, entry.method, entry.crc, bytes, bytes.length, entry.size);
    }

    void copy(Reader from, Entry entry) throws IOException {
      copy(from, entry, entry.name);
    }

    private void write(String name, int method, long crc, byte[] bytes, long compressed, long size)
        throws IOException {
      if (compressed >= 0xFFFFFFFFL || size >= 0xFFFFFFFFL) {
        throw new ZipException(name + " is too large");
      }
      byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
      ByteBuffer header = ByteBuffer.allocate(30 + nameBytes.length).order(ByteOrder.LITTLE_ENDIAN);
      header.putInt(LOCAL);
      header.putShort((short) (method == STORED ? 10 : 20));
      header.putShort((short) UTF8);
      header.putShort((short) method);
      header.putInt(DOS_TIME);
      header.putInt((int) crc);
      header.putInt((int) compressed);
      header.putInt((int) size);
      header.putShort((short) nameBytes.length);
      header.putShort((short) 0);
      header.put(nameBytes);
      written.add(new Entry(name, method, crc, compressed, size, position));
      out.write(header.array());
      out.write(bytes);
      position += header.capacity() + bytes.length;
    }

    @Override
    public void close() throws IOException {
      try {
        long directoryOffset = position;
        for (Entry entry : written) {
          byte[] nameBytes = entry.name.getBytes(StandardCharsets.UTF_8);
          boolean far = entry.offset >= 0xFFFFFFFFL;
          ByteBuffer header =
              ByteBuffer.allocate(46 + nameBytes.length + (far ? 12 : 0))
                  .order(ByteOrder.LITTLE_ENDIAN);
          header.putInt(CENTRAL);
          header.putShort((short) (far ? 45 : 20));
          header.putShort((short) (far ? 45 : entry.method == STORED ? 10 : 20));
          header.putShort((short) UTF8);
          header.putShort((short) entry.method);
          header.putInt(DOS_TIME);
          header.putInt((int) entry.crc);
          header.putInt((int) entry.compressedSize);
          header.putInt((int) entry.size);
          header.putShort((short) nameBytes.length);
          header.putShort((short) (far ? 12 : 0));
          header.putShort((short) 0); // comment
          header.putShort((short) 0); // disk
          header.putShort((short) 0); // internal attributes
          header.putInt(0); // external attributes
          header.putInt(far ? -1 : (int) entry.offset);
          header.put(nameBytes);
          if (far) {
            header.putShort((short) 1);
            header.putShort((short) 8);
            header.putLong(entry.offset);
          }
          out.write(header.array());
          position += header.capacity();
        }
        long directorySize = position - directoryOffset;
        long count = written.size();
        boolean zip64 =
            count >= 0xFFFF || directoryOffset >= 0xFFFFFFFFL || directorySize >= 0xFFFFFFFFL;
        if (zip64) {
          long end64 = position;
          ByteBuffer record = ByteBuffer.allocate(56 + 20).order(ByteOrder.LITTLE_ENDIAN);
          record.putInt(END64);
          record.putLong(44); // the record's size, after this field
          record.putShort((short) 45);
          record.putShort((short) 45);
          record.putInt(0);
          record.putInt(0);
          record.putLong(count);
          record.putLong(count);
          record.putLong(directorySize);
          record.putLong(directoryOffset);
          record.putInt(LOCATOR64);
          record.putInt(0);
          record.putLong(end64);
          record.putInt(1);
          out.write(record.array());
          position += record.capacity();
        }
        ByteBuffer end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        end.putInt(END);
        end.putShort((short) 0);
        end.putShort((short) 0);
        end.putShort((short) Math.min(count, 0xFFFF));
        end.putShort((short) Math.min(count, 0xFFFF));
        end.putInt((int) Math.min(directorySize, 0xFFFFFFFFL));
        end.putInt((int) Math.min(directoryOffset, 0xFFFFFFFFL));
        end.putShort((short) 0);
        out.write(end.array());
      } finally {
        if (deflater != null) deflater.end();
        out.close();
      }
    }
  }
}
