package ee.schimke.composeai.simulator.gl;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengles.GLES20;
import org.lwjgl.opengles.GLES30;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * The {@code GLES20} and {@code GLES30} methods the generated shadows cannot forward on their own
 * (strings in or out, a returned buffer, string arrays): each on the host's OpenGL ES when the
 * thread has a host context current ({@link HostGl}), else with no GPU ({@link NoGpuGles}).
 */
public final class HostGles {

  private HostGles() {}

  private static boolean host() {
    return HostGl.isCurrent();
  }

  // GLES20

  public static void glBindAttribLocation(int program, int index, String name) {
    if (host()) GLES20.glBindAttribLocation(program, index, name);
  }

  public static int glGetAttribLocation(int program, String name) {
    return host()
        ? GLES20.glGetAttribLocation(program, name)
        : NoGpuGles.glGetAttribLocation(program, name);
  }

  public static int glGetUniformLocation(int program, String name) {
    return host()
        ? GLES20.glGetUniformLocation(program, name)
        : NoGpuGles.glGetUniformLocation(program, name);
  }

  public static String glGetString(int name) {
    return host() ? GLES20.glGetString(name) : NoGpuGles.glGetString(name);
  }

  public static String glGetProgramInfoLog(int program) {
    return host() ? GLES20.glGetProgramInfoLog(program) : NoGpuGles.glGetProgramInfoLog(program);
  }

  public static String glGetShaderInfoLog(int shader) {
    return host() ? GLES20.glGetShaderInfoLog(shader) : NoGpuGles.glGetShaderInfoLog(shader);
  }

  public static String glGetShaderSource(int shader) {
    return host() ? GLES20.glGetShaderSource(shader) : "";
  }

  public static void glShaderSource(int shader, String source) {
    if (host()) GLES20.glShaderSource(shader, source);
  }

  /** The name, size and type of an active attribute or uniform, as Android's String variants. */
  private interface Active {
    String get(int program, int index, IntBuffer size, IntBuffer type);
  }

  private static String active(
      Active query, int program, int index, int[] size, int sizeOffset, int[] type, int typeOffset) {
    if (!host()) return "";
    try (MemoryStack stack = MemoryStack.stackPush()) {
      IntBuffer sizeOut = stack.mallocInt(1);
      IntBuffer typeOut = stack.mallocInt(1);
      String name = query.get(program, index, sizeOut, typeOut);
      if (size != null) size[sizeOffset] = sizeOut.get(0);
      if (type != null) type[typeOffset] = typeOut.get(0);
      return name;
    }
  }

  private static String active(Active query, int program, int index, IntBuffer size, IntBuffer type) {
    if (!host()) return "";
    try (MemoryStack stack = MemoryStack.stackPush()) {
      IntBuffer sizeOut = stack.mallocInt(1);
      IntBuffer typeOut = stack.mallocInt(1);
      String name = query.get(program, index, sizeOut, typeOut);
      if (size != null) size.put(size.position(), sizeOut.get(0));
      if (type != null) type.put(type.position(), typeOut.get(0));
      return name;
    }
  }

  public static String glGetActiveAttrib(
      int program, int index, int[] size, int sizeOffset, int[] type, int typeOffset) {
    return active(GLES20::glGetActiveAttrib, program, index, size, sizeOffset, type, typeOffset);
  }

  public static String glGetActiveAttrib(int program, int index, IntBuffer size, IntBuffer type) {
    return active(GLES20::glGetActiveAttrib, program, index, size, type);
  }

  public static String glGetActiveUniform(
      int program, int index, int[] size, int sizeOffset, int[] type, int typeOffset) {
    return active(GLES20::glGetActiveUniform, program, index, size, sizeOffset, type, typeOffset);
  }

  public static String glGetActiveUniform(int program, int index, IntBuffer size, IntBuffer type) {
    return active(GLES20::glGetActiveUniform, program, index, size, type);
  }

  // GLES30

  public static String glGetStringi(int name, int index) {
    return host() ? GLES30.glGetStringi(name, index) : null;
  }

  public static int glGetFragDataLocation(int program, String name) {
    return host() ? GLES30.glGetFragDataLocation(program, name) : -1;
  }

  public static int glGetUniformBlockIndex(int program, String name) {
    return host() ? GLES30.glGetUniformBlockIndex(program, name) : 0;
  }

  public static String glGetActiveUniformBlockName(int program, int index) {
    return host() ? GLES30.glGetActiveUniformBlockName(program, index) : "";
  }

  /** Android's: the name's capacity is what [name] has remaining. */
  public static void glGetActiveUniformBlockName(int program, int index, Buffer length, Buffer name) {
    if (!host()) return;
    try (GlMemory memory = GlMemory.open()) {
      GLES30.nglGetActiveUniformBlockName(
          program, index, name.remaining(), memory.buffer(length), memory.buffer(name));
    }
  }

  public static String glGetTransformFeedbackVarying(
      int program, int index, int[] size, int sizeOffset, int[] type, int typeOffset) {
    return active(
        GLES30::glGetTransformFeedbackVarying, program, index, size, sizeOffset, type, typeOffset);
  }

  public static String glGetTransformFeedbackVarying(
      int program, int index, IntBuffer size, IntBuffer type) {
    return active(GLES30::glGetTransformFeedbackVarying, program, index, size, type);
  }

  /** Deprecated on Android too: its name is one byte. */
  public static void glGetTransformFeedbackVarying(
      int program, int index, int bufsize, IntBuffer length, IntBuffer size, IntBuffer type, byte name) {
    throw new UnsupportedOperationException("deprecated");
  }

  public static void glTransformFeedbackVaryings(int program, String[] varyings, int bufferMode) {
    if (host()) GLES30.glTransformFeedbackVaryings(program, varyings, bufferMode);
  }

  public static void glGetUniformIndices(
      int program, String[] names, int[] indices, int indicesOffset) {
    if (!host()) return;
    try (MemoryStack stack = MemoryStack.stackPush()) {
      IntBuffer out = stack.mallocInt(names.length);
      GLES30.glGetUniformIndices(program, strings(stack, names), out);
      out.get(indices, indicesOffset, names.length);
    }
  }

  public static void glGetUniformIndices(int program, String[] names, IntBuffer indices) {
    if (!host()) return;
    try (MemoryStack stack = MemoryStack.stackPush()) {
      IntBuffer out = stack.mallocInt(names.length);
      GLES30.glGetUniformIndices(program, strings(stack, names), out);
      for (int i = 0; i < names.length; i++) indices.put(indices.position() + i, out.get(i));
    }
  }

  private static PointerBuffer strings(MemoryStack stack, String[] names) {
    PointerBuffer pointers = stack.mallocPointer(names.length);
    for (String name : names) pointers.put(stack.UTF8(name));
    return pointers.flip();
  }

  /** The mapped range as a direct buffer, as Android's binding returns it; null if unmapped. */
  public static Buffer glMapBufferRange(int target, int offset, int length, int access) {
    if (!host()) return null;
    long address = GLES30.nglMapBufferRange(target, offset, length, access);
    return address == 0 ? null : MemoryUtil.memByteBuffer(address, length);
  }

  /** The mapped buffer, its whole mapped length; null if [target]'s buffer is not mapped. */
  public static Buffer glGetBufferPointerv(int target, int pname) {
    if (!host()) return null;
    long address = GLES30.glGetBufferPointer(target, pname);
    if (address == 0) return null;
    int length = GLES20.glGetBufferParameteri(target, GLES30.GL_BUFFER_MAP_LENGTH);
    ByteBuffer buffer = MemoryUtil.memByteBuffer(address, length);
    return buffer;
  }
}
