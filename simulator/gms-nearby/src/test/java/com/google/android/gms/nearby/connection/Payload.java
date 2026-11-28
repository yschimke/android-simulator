package com.google.android.gms.nearby.connection;

import java.io.InputStream;
import java.util.concurrent.atomic.AtomicLong;

/** Test mirror of {@code com.google.android.gms.nearby.connection.Payload}. */
public final class Payload {

  public interface Type {
    int BYTES = 1;
    int FILE = 2;
    int STREAM = 3;
  }

  private static final AtomicLong IDS = new AtomicLong(1000L);

  private final long id;
  private final int type;
  private final byte[] bytes;
  private final File file;
  private final Stream stream;

  private Payload(long id, int type, byte[] bytes, File file, Stream stream) {
    this.id = id;
    this.type = type;
    this.bytes = bytes;
    this.file = file;
    this.stream = stream;
  }

  public static Payload fromBytes(byte[] bytes) {
    return new Payload(IDS.incrementAndGet(), Type.BYTES, bytes, null, null);
  }

  public static Payload fromFile(java.io.File javaFile) {
    return new Payload(
        IDS.incrementAndGet(), Type.FILE, null, new File(javaFile, javaFile.length()), null);
  }

  public static Payload fromStream(InputStream inputStream) {
    return new Payload(IDS.incrementAndGet(), Type.STREAM, null, null, new Stream(inputStream));
  }

  public long getId() {
    return id;
  }

  public int getType() {
    return type;
  }

  public byte[] asBytes() {
    return bytes;
  }

  public File asFile() {
    return file;
  }

  public Stream asStream() {
    return stream;
  }

  public static final class File {
    private final java.io.File javaFile;
    private final long size;

    private File(java.io.File javaFile, long size) {
      this.javaFile = javaFile;
      this.size = size;
    }

    public java.io.File asJavaFile() {
      return javaFile;
    }

    public long getSize() {
      return size;
    }
  }

  public static final class Stream {
    private final InputStream inputStream;

    private Stream(InputStream inputStream) {
      this.inputStream = inputStream;
    }

    public InputStream asInputStream() {
      return inputStream;
    }
  }
}
