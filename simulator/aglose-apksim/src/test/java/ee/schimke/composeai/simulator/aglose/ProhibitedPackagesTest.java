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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public class ProhibitedPackagesTest {

  /** As react-native-keyboard-controller declares it. */
  private static final String KEYBOARD = "java/com/example/Keyboard";

  private static final ProhibitedPackages PACKAGES =
      new ProhibitedPackages(List.of(KEYBOARD, "com/example/App", "java/util/List"));

  @Test
  public void onlyAJavaPackageThatTheJdkLacksIsServedUnderAnotherName() {
    assertEquals(KEYBOARD, PACKAGES.original(ProhibitedPackages.PREFIX + KEYBOARD));
    String list = ProhibitedPackages.PREFIX + "java/util/List";
    assertEquals(list, PACKAGES.original(list));
    assertEquals("com/example/App", PACKAGES.original("com/example/App"));
  }

  @Test
  public void aClassThatNamesNoneIsLeftAsItIs() {
    byte[] app = type("com/example/App", "java/util/List", "java.com.example");
    assertSame(app, PACKAGES.rename(app));
    byte[] other = type("com/example/App", KEYBOARD, "");
    assertSame(other, new ProhibitedPackages(List.of("com/example/App")).rename(other));
  }

  @Test
  public void theJvmDefinesTheClassAndWhatNamesItFindsIt() throws Exception {
    Map<String, byte[]> classes = new HashMap<>();
    byte[] keyboard = PACKAGES.rename(type(KEYBOARD, "java/lang/Object", "unrelated"));
    byte[] app = PACKAGES.rename(type("com/example/App", KEYBOARD, "java.com.example.Keyboard"));
    classes.put("composeai.relocated.java.com.example.Keyboard", keyboard);
    classes.put("com.example.App", app);
    ClassLoader loader =
        new ClassLoader(getClass().getClassLoader()) {
          @Override
          protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = classes.get(name);
            if (bytes == null) throw new ClassNotFoundException(name);
            return defineClass(name, bytes, 0, bytes.length);
          }
        };
    Object made = loader.loadClass("com.example.App").getMethod("make").invoke(null);
    assertNotNull(made);
    // The name in a string constant, as Class.forName would be given it.
    Object name = loader.loadClass("com.example.App").getMethod("name").invoke(null);
    assertSame(made.getClass(), loader.loadClass((String) name));
  }

  /** {@code class name { static Object make() { return new made(); } static String name() } }. */
  private static byte[] type(String name, String made, String constant) {
    ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
    MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(Opcodes.ALOAD, 0);
    init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    init.visitInsn(Opcodes.RETURN);
    init.visitMaxs(0, 0);
    init.visitEnd();
    int access = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
    MethodVisitor make = writer.visitMethod(access, "make", "()Ljava/lang/Object;", null, null);
    make.visitCode();
    make.visitTypeInsn(Opcodes.NEW, made);
    make.visitInsn(Opcodes.DUP);
    make.visitMethodInsn(Opcodes.INVOKESPECIAL, made, "<init>", "()V", false);
    make.visitInsn(Opcodes.ARETURN);
    make.visitMaxs(0, 0);
    make.visitEnd();
    MethodVisitor string = writer.visitMethod(access, "name", "()Ljava/lang/String;", null, null);
    string.visitCode();
    string.visitLdcInsn(constant);
    string.visitInsn(Opcodes.ARETURN);
    string.visitMaxs(0, 0);
    string.visitEnd();
    writer.visitEnd();
    return writer.toByteArray();
  }
}
