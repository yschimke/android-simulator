/*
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
 */
package ee.schimke.composeai.simulator.aglose;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

/**
 * An app's classes in {@code java.*} packages that the JDK does not have. ART defines them (a
 * library declaring {@code package java.com.example} by mistake, as react-native-keyboard-controller
 * does); the JVM refuses to. They are served under another name, and every class that names one is
 * rewritten to match, as {@code LibraryRelocation} does for APKs converted ahead of the launch.
 *
 * <p>An app without any, nearly all of them, has its classes left as they are.
 */
final class ProhibitedPackages {

  /** {@code LibraryRelocation.PREFIX}: a class is the same one whichever translator served it. */
  static final String PREFIX = "composeai/relocated/";

  /** Each such class's own internal name, by the one it is served under. */
  private final Map<String, String> originals = new HashMap<>();

  private final Map<String, String> renames = new HashMap<>();

  private final Remapper remapper =
      new Remapper() {
        @Override
        public String map(String internalName) {
          return renames.getOrDefault(internalName, internalName);
        }

        /** A constant that is exactly a class's name is one: {@code Class.forName}'s argument. */
        @Override
        public Object mapValue(Object value) {
          if (value instanceof String text) {
            String slashes = renames.get(text);
            if (slashes != null) return slashes;
            String dots = text.indexOf('/') < 0 ? renames.get(text.replace('.', '/')) : null;
            return dots != null ? dots.replace('/', '.') : text;
          }
          return super.mapValue(value);
        }
      };

  /** [classes]: the internal names of all the app's classes. */
  ProhibitedPackages(Iterable<String> classes) {
    for (String name : classes) {
      if (!name.startsWith("java/")) continue;
      if (ClassLoader.getSystemResource(name + ".class") != null) continue;
      renames.put(name, PREFIX + name);
      originals.put(PREFIX + name, name);
    }
  }

  /** The app's own name for the class served as [internalName], or [internalName] itself. */
  String original(String internalName) {
    return originals.getOrDefault(internalName, internalName);
  }

  /** A translated class, [bytes], with the classes it names renamed; the same array if none are. */
  byte[] rename(byte[] bytes) {
    if (renames.isEmpty() || !mentionsAny(bytes)) return bytes;
    ClassWriter writer = new ClassWriter(0);
    new ClassReader(bytes).accept(new ClassRemapper(writer, remapper), 0);
    return writer.toByteArray();
  }

  private boolean mentionsAny(byte[] bytes) {
    // Every name is ASCII or modified UTF-8, whose bytes this keeps one to one.
    String text = new String(bytes, StandardCharsets.ISO_8859_1);
    for (String name : renames.keySet()) {
      String raw =
          new String(name.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
      if (text.contains(raw) || text.contains(raw.replace('/', '.'))) return true;
    }
    return false;
  }
}
