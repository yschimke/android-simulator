package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RawZipTest {
  @Rule public TemporaryFolder temp = new TemporaryFolder();

  private static byte[] bytes(String text) {
    return text.repeat(20).getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] read(ZipFile zip, String name) throws IOException {
    ZipEntry entry = zip.getEntry(name);
    assertNotNull(name, entry);
    try (InputStream in = zip.getInputStream(entry)) {
      return in.readAllBytes();
    }
  }

  @Test
  public void entriesWrittenOrCopiedReadBackAsTheyWere() throws IOException {
    // The source as ZipOutputStream writes it: sizes after the data, in a data descriptor.
    Path source = temp.newFile("source.jar").toPath();
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(source))) {
      zip.putNextEntry(new ZipEntry("a/A.class"));
      zip.write(bytes("deflated"));
      zip.closeEntry();
      ZipEntry stored = new ZipEntry("ünïcode/B.txt");
      byte[] data = bytes("stored");
      java.util.zip.CRC32 crc = new java.util.zip.CRC32();
      crc.update(data);
      stored.setMethod(ZipEntry.STORED);
      stored.setSize(data.length);
      stored.setCompressedSize(data.length);
      stored.setCrc(crc.getValue());
      zip.putNextEntry(stored);
      zip.write(data);
      zip.closeEntry();
    }

    Path out = temp.newFile("out.jar").toPath();
    try (RawZip.Reader reader = new RawZip.Reader(source);
        RawZip.Writer writer = new RawZip.Writer(out, 6)) {
      writer.copy(reader, reader.get("a/A.class"));
      writer.copy(reader, reader.get("ünïcode/B.txt"), "renamed/B.txt");
      writer.add("c/C.class", bytes("new"));
      writer.add("empty", new byte[0]);
    }

    try (ZipFile zip = new ZipFile(out.toFile())) {
      assertArrayEquals(bytes("deflated"), read(zip, "a/A.class"));
      assertEquals(ZipEntry.STORED, zip.getEntry("renamed/B.txt").getMethod());
      assertArrayEquals(bytes("stored"), read(zip, "renamed/B.txt"));
      assertEquals(ZipEntry.DEFLATED, zip.getEntry("c/C.class").getMethod());
      assertArrayEquals(bytes("new"), read(zip, "c/C.class"));
      assertArrayEquals(new byte[0], read(zip, "empty"));
    }
  }

  @Test
  public void levelZeroStores() throws IOException {
    Path out = temp.newFile("stored.jar").toPath();
    try (RawZip.Writer writer = new RawZip.Writer(out, 0)) {
      writer.add("A.class", bytes("a"));
    }
    try (ZipFile zip = new ZipFile(out.toFile());
        RawZip.Reader reader = new RawZip.Reader(out)) {
      assertEquals(ZipEntry.STORED, zip.getEntry("A.class").getMethod());
      assertArrayEquals(bytes("a"), read(zip, "A.class"));
      assertEquals(RawZip.STORED, reader.get("A.class").method);
      assertArrayEquals(bytes("a"), reader.stored(reader.get("A.class")));
    }
  }

  @Test
  public void moreEntriesThanAZipCountsAreZip64AndCopyAgain() throws IOException {
    int count = 70_000;
    Path first = temp.newFile("first.jar").toPath();
    try (RawZip.Writer writer = new RawZip.Writer(first, 1)) {
      for (int i = 0; i < count; i++) writer.add("p/C" + i + ".class", bytes("class " + i));
    }
    try (ZipFile zip = new ZipFile(first.toFile())) {
      assertEquals(count, Collections.list(zip.entries()).size());
      assertArrayEquals(bytes("class 69999"), read(zip, "p/C69999.class"));
    }
    // Read back through its zip64 records, and copied whole.
    Path second = temp.newFile("second.jar").toPath();
    try (RawZip.Reader reader = new RawZip.Reader(first);
        RawZip.Writer writer = new RawZip.Writer(second, 1)) {
      for (int i = 0; i < count; i++) writer.copy(reader, reader.get("p/C" + i + ".class"));
    }
    assertArrayEquals(
        "the same entries make the same jar",
        Files.readAllBytes(first),
        Files.readAllBytes(second));
  }
}
