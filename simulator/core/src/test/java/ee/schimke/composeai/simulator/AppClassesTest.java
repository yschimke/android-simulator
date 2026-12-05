package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;
import org.objectweb.asm.Opcodes;

/** {@link AppClasses} and {@link AndroidNioUtils}: ART's core classes found by name. */
public class AppClassesTest {

  @Test
  public void artsNioUtilsIsFoundByName() throws Exception {
    assertSame(AndroidNioUtils.class, AppClasses.forName("java.nio.NioUtils"));
    assertSame(String.class, AppClasses.forName("java.lang.String"));
    assertSame(
        AndroidNioUtils.class,
        AppClasses.forName("java.nio.NioUtils", false, getClass().getClassLoader()));
  }

  /** Material Files' archive writer: a channel over the descriptor it opened, by reflection. */
  @Test
  public void newFileChannelWritesThroughTheAppsDescriptor() throws Exception {
    Method newFileChannel =
        AppClasses.forName("java.nio.NioUtils")
            .getDeclaredMethod(
                "newFileChannel", Closeable.class, FileDescriptor.class, int.class);
    File file = File.createTempFile("nio", ".zip");
    try (FileOutputStream out = new FileOutputStream(file)) {
      FileChannel channel =
          (FileChannel) newFileChannel.invoke(null, out, out.getFD(), /* O_WRONLY */ 1);
      channel.write(ByteBuffer.wrap("archive".getBytes(StandardCharsets.UTF_8)));
    }
    assertEquals("archive", Files.readString(file.toPath()));

    try (RandomAccessFile both = new RandomAccessFile(file, "rw")) {
      FileChannel channel =
          (FileChannel) newFileChannel.invoke(null, both, both.getFD(), /* O_RDWR */ 2);
      ByteBuffer read = ByteBuffer.allocate(7);
      channel.read(read, 0);
      assertEquals("archive", new String(read.array(), StandardCharsets.UTF_8));
      channel.write(ByteBuffer.wrap("!".getBytes(StandardCharsets.UTF_8)), 7);
      channel.close();
    }
    assertEquals("archive!", Files.readString(file.toPath()));
    file.delete();
  }

  @Test
  public void theConverterRewritesClassForName() {
    assertTrue(
        ApkClassConverter.isClassForName(
            Opcodes.INVOKESTATIC,
            "java/lang/Class",
            "forName",
            "(Ljava/lang/String;)Ljava/lang/Class;"));
    assertTrue(
        ApkClassConverter.isClassForName(
            Opcodes.INVOKESTATIC,
            "java/lang/Class",
            "forName",
            "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;"));
    assertFalse(
        ApkClassConverter.isClassForName(
            Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getName", "()Ljava/lang/String;"));
  }
}
