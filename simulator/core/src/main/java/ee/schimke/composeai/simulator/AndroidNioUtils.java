package ee.schimke.composeai.simulator;

import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;

/**
 * ART's {@code java.nio.NioUtils}, for the apps that call it by reflection ({@link AppClasses}):
 * {@code newFileChannel}, a {@link FileChannel} over a file descriptor the app opened itself, with
 * the access its {@code open(2)} flags gave.
 */
public final class AndroidNioUtils {

  private AndroidNioUtils() {}

  private static final int O_ACCMODE = 3;
  private static final int O_RDONLY = 0;
  private static final int O_WRONLY = 1;
  private static final int O_APPEND = 02000;

  /**
   * A channel over [fd]. A read-only or write-only one is the JDK's own stream channel over [fd],
   * and closing it closes [fd]; one that reads and writes opens the same file again through {@code
   * /dev/fd}, since the JDK has no public read-write channel over a descriptor, and [fd] stays the
   * app's to close (through [ioObject], as it would anyway).
   */
  public static FileChannel newFileChannel(Closeable ioObject, FileDescriptor fd, int mode) {
    int access = mode & O_ACCMODE;
    if (access == O_RDONLY) return new FileInputStream(fd).getChannel();
    if (access == O_WRONLY) return new FileOutputStream(fd).getChannel();
    Set<OpenOption> options = new HashSet<>();
    options.add(StandardOpenOption.READ);
    options.add(StandardOpenOption.WRITE);
    if ((mode & O_APPEND) != 0) options.add(StandardOpenOption.APPEND);
    try {
      return FileChannel.open(Path.of("/dev/fd", Integer.toString(fd(fd))), options);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static int fd(FileDescriptor descriptor) {
    try {
      Field fd = FileDescriptor.class.getDeclaredField("fd");
      fd.setAccessible(true);
      return fd.getInt(descriptor);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }
}
