package ee.schimke.composeai.simulator;

import android.content.Intent;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * An APK's {@code <queries>}, read from its binary {@code AndroidManifest.xml}: the packages it
 * names, the intents (action, categories, data scheme and MIME type) and the provider authorities.
 * The platform's {@code PackageParser} that the simulator parses manifests with predates them.
 */
final class ManifestQueries {

  private static final int RES_STRING_POOL_TYPE = 0x0001;
  private static final int RES_XML_RESOURCE_MAP_TYPE = 0x0180;
  private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
  private static final int RES_XML_END_ELEMENT_TYPE = 0x0103;
  private static final int TYPE_STRING = 0x03;
  private static final int UTF8_FLAG = 1 << 8;

  private static final int ATTR_NAME = 0x01010003;
  private static final int ATTR_AUTHORITIES = 0x01010018;
  private static final int ATTR_MIME_TYPE = 0x01010026;
  private static final int ATTR_SCHEME = 0x01010027;

  final Set<String> packages = new LinkedHashSet<>();
  final List<Intent> intents = new ArrayList<>();
  final Set<String> authorities = new LinkedHashSet<>();

  /** [apk]'s queries; none when it cannot be read. */
  static ManifestQueries of(File apk) {
    ManifestQueries queries = new ManifestQueries();
    try (ZipFile zip = new ZipFile(apk)) {
      ZipEntry entry = zip.getEntry("AndroidManifest.xml");
      if (entry == null) return queries;
      try (InputStream in = zip.getInputStream(entry)) {
        queries.read(in.readAllBytes());
      }
    } catch (IOException | RuntimeException e) {
      System.err.println("package visibility: cannot read " + apk + "'s <queries>: " + e);
    }
    return queries;
  }

  private void read(byte[] bytes) {
    ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    List<String> strings = List.of();
    int[] ids = new int[0];
    int depthInQueries = 0;
    Intent intent = null;
    int offset = buffer.getShort(2) & 0xffff;
    while (offset + 8 <= bytes.length) {
      int type = buffer.getShort(offset) & 0xffff;
      int headerSize = buffer.getShort(offset + 2) & 0xffff;
      int size = buffer.getInt(offset + 4);
      if (size <= 0 || offset + size > bytes.length) break;
      if (type == RES_STRING_POOL_TYPE) {
        strings = stringPool(buffer, offset);
      } else if (type == RES_XML_RESOURCE_MAP_TYPE) {
        ids = new int[(size - headerSize) / 4];
        for (int i = 0; i < ids.length; i++) ids[i] = buffer.getInt(offset + headerSize + i * 4);
      } else if (type == RES_XML_END_ELEMENT_TYPE) {
        String element = string(strings, buffer.getInt(offset + headerSize + 4));
        if (depthInQueries > 0) {
          depthInQueries--;
          if ("intent".equals(element) && intent != null) {
            intents.add(intent);
            intent = null;
          }
        }
      } else if (type == RES_XML_START_ELEMENT_TYPE) {
        int ext = offset + headerSize;
        String element = string(strings, buffer.getInt(ext + 4));
        if (depthInQueries > 0 || "queries".equals(element)) {
          depthInQueries++;
          int attributeStart = buffer.getShort(ext + 8) & 0xffff;
          int attributeSize = buffer.getShort(ext + 10) & 0xffff;
          int count = buffer.getShort(ext + 12) & 0xffff;
          String name = null, authorities = null, scheme = null, mimeType = null;
          for (int i = 0; i < count; i++) {
            int at = ext + attributeStart + i * attributeSize;
            int nameIndex = buffer.getInt(at + 4);
            int id = nameIndex >= 0 && nameIndex < ids.length ? ids[nameIndex] : 0;
            String attribute = string(strings, nameIndex);
            int raw = buffer.getInt(at + 8);
            int dataType = bytes[at + 15] & 0xff;
            int data = buffer.getInt(at + 16);
            String text =
                raw >= 0 ? string(strings, raw) : dataType == TYPE_STRING ? string(strings, data) : null;
            if (id == ATTR_NAME || "name".equals(attribute)) name = text;
            else if (id == ATTR_AUTHORITIES || "authorities".equals(attribute)) authorities = text;
            else if (id == ATTR_SCHEME || "scheme".equals(attribute)) scheme = text;
            else if (id == ATTR_MIME_TYPE || "mimeType".equals(attribute)) mimeType = text;
          }
          if ("package".equals(element) && name != null) packages.add(name);
          if ("provider".equals(element) && authorities != null) {
            for (String authority : authorities.split(";")) this.authorities.add(authority);
          }
          if ("intent".equals(element)) intent = new Intent();
          if (intent != null) {
            if ("action".equals(element) && name != null) intent.setAction(name);
            if ("category".equals(element) && name != null) intent.addCategory(name);
            if ("data".equals(element)) {
              Uri uri = scheme == null ? intent.getData() : Uri.parse(scheme + ":");
              String mime = mimeType != null ? mimeType : intent.getType();
              if (uri != null && mime != null) intent.setDataAndType(uri, mime);
              else if (uri != null) intent.setData(uri);
              else if (mime != null) intent.setType(mime);
            }
          }
        }
      }
      offset += size;
    }
  }

  private static String string(List<String> strings, int index) {
    return index >= 0 && index < strings.size() ? strings.get(index) : null;
  }

  private static List<String> stringPool(ByteBuffer buffer, int chunk) {
    int count = buffer.getInt(chunk + 8);
    int flags = buffer.getInt(chunk + 16);
    int stringsStart = buffer.getInt(chunk + 20);
    int headerSize = buffer.getShort(chunk + 2) & 0xffff;
    boolean utf8 = (flags & UTF8_FLAG) != 0;
    List<String> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int at = chunk + stringsStart + buffer.getInt(chunk + headerSize + i * 4);
      out.add(utf8 ? utf8(buffer, at) : utf16(buffer, at));
    }
    return out;
  }

  private static String utf8(ByteBuffer buffer, int start) {
    int at = start;
    at += (buffer.get(at) & 0x80) != 0 ? 2 : 1;
    int length = buffer.get(at) & 0xff;
    if ((length & 0x80) != 0) {
      length = ((length & 0x7f) << 8) | (buffer.get(at + 1) & 0xff);
      at += 2;
    } else {
      at += 1;
    }
    byte[] bytes = new byte[length];
    for (int i = 0; i < length; i++) bytes[i] = buffer.get(at + i);
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private static String utf16(ByteBuffer buffer, int start) {
    int at = start;
    int length = buffer.getShort(at) & 0xffff;
    if ((length & 0x8000) != 0) {
      length = ((length & 0x7fff) << 16) | (buffer.getShort(at + 2) & 0xffff);
      at += 4;
    } else {
      at += 2;
    }
    char[] chars = new char[length];
    for (int i = 0; i < length; i++) chars[i] = (char) buffer.getShort(at + i * 2);
    return new String(chars);
  }
}
