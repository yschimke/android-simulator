package ee.schimke.composeai.simulator.shadows;

import android.os.ParcelFileDescriptor;
import android.os.Parcel;
import android.os.Parcelable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowParcelFileDescriptor;
import org.robolectric.util.ReflectionHelpers;

/**
 * Robolectric's {@code ParcelFileDescriptor} shadow, which can cross between the device's apps and
 * processes: Robolectric backs each one with a host file (a pipe's too) and parcels an id into its
 * JVM's table, which another app's simulator cannot read. With a device bus it is parcelled as the
 * file's path, mode and position, and the receiving app opens the same file there, as a descriptor
 * passed over the binder is the same open file in the other process: what one side writes, the
 * other reads. Added to the shadow map by name, by {@code SimulatorSandbox}.
 *
 * <p>{@code createPipe()} makes a real pipe, a named FIFO, where Robolectric's is a temporary file
 * both ends share: a reader that gets ahead of the writer then saw the end of the file, where a
 * pipe's reader waits for more and sees the end only when the writer closes. A provider's {@code
 * openPipeHelper} streams through one. Its ends cross to another app or process by the FIFO's path.
 */
@Implements(ParcelFileDescriptor.class)
public class SimulatorShadowParcelFileDescriptor extends ShadowParcelFileDescriptor {

  /** Written before a path in place of Robolectric's id: "PfDp". */
  static final int MAGIC = 0x50664470;

  private static final String BUS_PROPERTY = "composeai.simulator.device.bus";

  /** The directory of this JVM's pipes, made on the first; null when FIFOs cannot be made here. */
  private static volatile Path pipes;

  private static final java.util.concurrent.atomic.AtomicLong nextPipe =
      new java.util.concurrent.atomic.AtomicLong();

  /** Closes a pipe's read end handed to another process once that one has had time to open it. */
  private static final ScheduledExecutorService closer =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread thread = new Thread(r, "pipe-closer");
            thread.setDaemon(true);
            return thread;
          });

  /** How long a handed-over pipe end stays open here, so the pipe and what it holds outlive it. */
  private static final long HANDOVER_S = 30;

  /** Whether [path] is one of the device's pipes (this JVM's or another's). */
  static boolean isPipe(String path) {
    return path != null && path.contains(File.separator + "simulator-pipes-");
  }

  /** A new FIFO; null when this host cannot make one (no mkfifo). */
  private static Path newFifo() {
    try {
      Path dir = pipes;
      if (dir == null) {
        synchronized (SimulatorShadowParcelFileDescriptor.class) {
          if (pipes == null) {
            pipes = Files.createTempDirectory("simulator-pipes-");
            pipes.toFile().deleteOnExit();
          }
          dir = pipes;
        }
      }
      Path fifo = dir.resolve("pipe-" + nextPipe.incrementAndGet());
      Process mkfifo = new ProcessBuilder("mkfifo", fifo.toString()).redirectErrorStream(true).start();
      if (!mkfifo.waitFor(10, TimeUnit.SECONDS) || mkfifo.exitValue() != 0) return null;
      fifo.toFile().deleteOnExit();
      return fifo;
    } catch (IOException e) {
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    }
  }

  /**
   * {@code createPipe()}: a read end and a write end of one pipe. The write end is opened first,
   * read and write as a FIFO's must be to open without waiting for a reader; it is the pipe's only
   * writer, so the read end sees the end once it closes.
   */
  @Implementation
  protected static ParcelFileDescriptor[] createPipe() throws IOException {
    Path fifo = newFifo();
    if (fifo == null) {
      return ReflectionHelpers.callStaticMethod(ShadowParcelFileDescriptor.class, "createPipe");
    }
    ParcelFileDescriptor write =
        ParcelFileDescriptor.open(fifo.toFile(), ParcelFileDescriptor.MODE_WRITE_ONLY);
    ParcelFileDescriptor read =
        ParcelFileDescriptor.open(fifo.toFile(), ParcelFileDescriptor.MODE_READ_ONLY);
    // Both open now, not when first used: a pipe whose ends are not all open yet loses what its
    // writer wrote once that closes.
    ReflectionHelpers.callInstanceMethod(Shadow.extract(write), "getFile");
    ReflectionHelpers.callInstanceMethod(Shadow.extract(read), "getFile");
    return new ParcelFileDescriptor[] {read, write};
  }

  /**
   * One end of a pipe another process handed over. A read end opens without waiting for a writer,
   * which a FIFO's read end otherwise does: a read-write open first (a writer of its own), then
   * the read end, then that writer closed again, so the end comes when the pipe's writers close.
   */
  private static ParcelFileDescriptor openPipeEnd(File fifo, int mode) throws IOException {
    boolean readOnly =
        (mode & ParcelFileDescriptor.MODE_READ_WRITE) == ParcelFileDescriptor.MODE_READ_ONLY;
    if (!readOnly) return ParcelFileDescriptor.open(fifo, mode);
    try (RandomAccessFile opener = new RandomAccessFile(fifo, "rw")) {
      return ParcelFileDescriptor.open(fifo, ParcelFileDescriptor.MODE_READ_ONLY);
    }
  }

  static final Parcelable.Creator<ParcelFileDescriptor> CREATOR =
      new Parcelable.Creator<ParcelFileDescriptor>() {
        @Override
        public ParcelFileDescriptor createFromParcel(Parcel in) {
          int start = in.dataPosition();
          if (in.readInt() == MAGIC) {
            String path = in.readString();
            int mode = in.readInt();
            long position = in.readLong();
            try {
              if (isPipe(path)) return openPipeEnd(new File(path), mode);
              // The same file, not truncated or created again: it is already open on the other side.
              ParcelFileDescriptor pfd =
                  ParcelFileDescriptor.open(
                      new File(path),
                      mode
                          & ~(ParcelFileDescriptor.MODE_TRUNCATE
                              | ParcelFileDescriptor.MODE_CREATE));
              RandomAccessFile file =
                  ReflectionHelpers.callInstanceMethod(Shadow.extract(pfd), "getFile");
              if ((mode & ParcelFileDescriptor.MODE_APPEND) == 0) file.seek(position);
              return pfd;
            } catch (IOException e) {
              throw new IllegalStateException("cannot open the descriptor's file " + path, e);
            }
          }
          in.setDataPosition(start);
          Parcelable.Creator<ParcelFileDescriptor> robolectric =
              ReflectionHelpers.getStaticField(ShadowParcelFileDescriptor.class, "CREATOR");
          return robolectric.createFromParcel(in);
        }

        @Override
        public ParcelFileDescriptor[] newArray(int size) {
          return new ParcelFileDescriptor[size];
        }
      };

  @Implementation
  protected static void __staticInitializer__() {
    Shadow.directInitialize(ParcelFileDescriptor.class);
    ReflectionHelpers.setStaticField(ParcelFileDescriptor.class, "CREATOR", CREATOR);
  }

  @Implementation
  @Override
  protected void writeToParcel(Parcel out, int flags) {
    File file = ReflectionHelpers.getField(this, "origFile");
    if (System.getProperty(BUS_PROPERTY) == null || file == null) {
      super.writeToParcel(out, flags);
      return;
    }
    int mode = ReflectionHelpers.getField(this, "origMode");
    long position;
    try {
      RandomAccessFile open = ReflectionHelpers.callInstanceMethod(this, "getFile");
      position = open.getFilePointer();
    } catch (IOException | RuntimeException e) {
      position = 0;
    }
    out.writeInt(MAGIC);
    out.writeString(file.getAbsolutePath());
    out.writeInt(mode);
    out.writeLong(position);
    if ((flags & Parcelable.PARCELABLE_WRITE_RETURN_VALUE) != 0) {
      boolean readEnd =
          (mode & ParcelFileDescriptor.MODE_READ_WRITE) == ParcelFileDescriptor.MODE_READ_ONLY;
      if (readEnd && isPipe(file.getAbsolutePath())) {
        // A pipe's read end: open here a while yet, so the pipe, and what its writer has written,
        // outlives this end until the other process has opened its own. A pipe is freed with its
        // last open end, and the writer may already be done. (A reader's end does not hold back
        // its end of file; a writer's would.)
        closer.schedule(this::closeQuietly, HANDOVER_S, TimeUnit.SECONDS);
        return;
      }
      closeQuietly();
    }
  }

  private void closeQuietly() {
    try {
      close();
    } catch (IOException e) {
      // Closing what was handed over: nothing left to do with it here.
    }
  }
}
