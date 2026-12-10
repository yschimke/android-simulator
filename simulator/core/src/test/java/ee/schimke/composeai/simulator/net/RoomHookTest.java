package ee.schimke.composeai.simulator.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.inspect.RoomTrackers;
import org.junit.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public class RoomHookTest {

  /** A class named as Room's tracker: a constructor and an empty refreshVersionsAsync(). */
  private static byte[] tracker() {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, RoomHook.INVALIDATION_TRACKER, null,
        "java/lang/Object", null);
    MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(Opcodes.ALOAD, 0);
    init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    init.visitInsn(Opcodes.RETURN);
    init.visitMaxs(0, 0);
    init.visitEnd();
    MethodVisitor refresh =
        cw.visitMethod(Opcodes.ACC_PUBLIC, "refreshVersionsAsync", "()V", null, null);
    refresh.visitCode();
    refresh.visitInsn(Opcodes.RETURN);
    refresh.visitMaxs(0, 0);
    refresh.visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  @Test
  public void onlyRoomsTrackerIsWanted() {
    assertTrue(RoomHook.wants("androidx/room/InvalidationTracker.class"));
    assertFalse(RoomHook.wants("androidx/room/RoomDatabase.class"));
  }

  @Test
  public void eachTrackerTheConstructorMakesIsRecordedAndRefreshes() throws Exception {
    byte[] rewritten = RoomHook.rewrite(tracker());
    ClassLoader loader =
        new ClassLoader(RoomHookTest.class.getClassLoader()) {
          @Override
          protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (!name.equals("androidx.room.InvalidationTracker")) throw new ClassNotFoundException(name);
            return defineClass(name, rewritten, 0, rewritten.length);
          }
        };
    int before = RoomTrackers.refreshAll();
    Object made = loader.loadClass("androidx.room.InvalidationTracker").getConstructor().newInstance();
    assertEquals(before + 1, RoomTrackers.refreshAll());
    assertTrue(made != null);
  }

  @Test
  public void bytesItCannotReadAreLeftAlone() {
    byte[] junk = {1, 2, 3};
    assertArrayEquals(junk, RoomHook.rewrite(junk));
  }
}
