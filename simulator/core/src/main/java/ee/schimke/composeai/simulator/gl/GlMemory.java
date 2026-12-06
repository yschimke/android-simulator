package ee.schimke.composeai.simulator.gl;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import org.lwjgl.system.MemoryUtil;

/**
 * The memory behind one forwarded OpenGL ES call ({@code SimulatorShadowGLES20}): the native
 * address of each array or buffer argument, as Android's own bindings take them.
 *
 * <ul>
 *   <li>A direct buffer is passed as is, from its position, as on a device.
 *   <li>A heap buffer or an array (from its offset) is copied into native memory for the call and
 *       back out after it ({@link #close}), so a call that writes ({@code glGetIntegerv}, {@code
 *       glReadPixels}) writes into it. A read-only buffer is not copied back.
 *   <li>Null is a null pointer.
 * </ul>
 *
 * <p>Only for a call that does not keep the pointer: {@code glVertexAttribPointer} keeps it, and
 * takes a direct buffer ({@link #retained}).
 */
public final class GlMemory implements AutoCloseable {

  private static final int MAX_ARGUMENTS = 8;

  private final long[] addresses = new long[MAX_ARGUMENTS];
  private final Object[] targets = new Object[MAX_ARGUMENTS];
  private final int[] offsets = new int[MAX_ARGUMENTS];
  private final int[] counts = new int[MAX_ARGUMENTS];
  private int size;

  private static final ThreadLocal<GlMemory> FREE = new ThreadLocal<>();

  private GlMemory() {}

  /** Memory for one call, from the thread's spare one where it has one. Close it after the call. */
  public static GlMemory open() {
    GlMemory memory = FREE.get();
    if (memory == null) return new GlMemory();
    FREE.remove();
    return memory;
  }

  /** The address of [buffer]'s contents from its position, for a call that keeps it. */
  public static long retained(Buffer buffer) {
    if (buffer == null) return 0;
    if (!buffer.isDirect()) {
      throw new IllegalArgumentException("Must use a native order direct Buffer");
    }
    return MemoryUtil.memAddress(buffer);
  }

  /** The address of [buffer]'s contents from its position. */
  public long buffer(Buffer buffer) {
    if (buffer == null) return 0;
    if (buffer.isDirect()) return MemoryUtil.memAddress(buffer);
    int shift = shift(buffer);
    int count = buffer.remaining();
    long address = MemoryUtil.nmemAllocChecked(Math.max(1L, (long) count << shift));
    Object target = buffer.isReadOnly() ? null : buffer;
    copyIn(buffer, address);
    return keep(address, target, buffer.position(), count);
  }

  public long array(byte[] array, int offset) {
    if (array == null) return 0;
    int count = remaining(array.length, offset);
    long address = MemoryUtil.nmemAllocChecked(Math.max(1, count));
    MemoryUtil.memByteBuffer(address, count).put(array, offset, count);
    return keep(address, array, offset, count);
  }

  public long array(boolean[] array, int offset) {
    if (array == null) return 0;
    int count = remaining(array.length, offset);
    long address = MemoryUtil.nmemAllocChecked(Math.max(1, count));
    for (int i = 0; i < count; i++) MemoryUtil.memPutByte(address + i, array[offset + i] ? (byte) 1 : 0);
    return keep(address, array, offset, count);
  }

  public long array(short[] array, int offset) {
    if (array == null) return 0;
    int count = remaining(array.length, offset);
    long address = MemoryUtil.nmemAllocChecked(Math.max(1L, (long) count << 1));
    MemoryUtil.memShortBuffer(address, count).put(array, offset, count);
    return keep(address, array, offset, count);
  }

  public long array(int[] array, int offset) {
    if (array == null) return 0;
    int count = remaining(array.length, offset);
    long address = MemoryUtil.nmemAllocChecked(Math.max(1L, (long) count << 2));
    MemoryUtil.memIntBuffer(address, count).put(array, offset, count);
    return keep(address, array, offset, count);
  }

  public long array(float[] array, int offset) {
    if (array == null) return 0;
    int count = remaining(array.length, offset);
    long address = MemoryUtil.nmemAllocChecked(Math.max(1L, (long) count << 2));
    MemoryUtil.memFloatBuffer(address, count).put(array, offset, count);
    return keep(address, array, offset, count);
  }

  public long array(long[] array, int offset) {
    if (array == null) return 0;
    int count = remaining(array.length, offset);
    long address = MemoryUtil.nmemAllocChecked(Math.max(1L, (long) count << 3));
    MemoryUtil.memLongBuffer(address, count).put(array, offset, count);
    return keep(address, array, offset, count);
  }

  private static int remaining(int length, int offset) {
    if (offset < 0) throw new IllegalArgumentException("offset < 0");
    if (offset > length) throw new IllegalArgumentException("length - offset < 0");
    return length - offset;
  }

  private long keep(long address, Object target, int offset, int count) {
    if (size == MAX_ARGUMENTS) {
      MemoryUtil.nmemFree(address);
      throw new IllegalStateException("Too many array arguments");
    }
    addresses[size] = address;
    targets[size] = target;
    offsets[size] = offset;
    counts[size] = count;
    size++;
    return address;
  }

  /** Copies what the call wrote back into the arrays and heap buffers, and frees the copies. */
  @Override
  public void close() {
    for (int i = 0; i < size; i++) {
      long address = addresses[i];
      Object target = targets[i];
      int offset = offsets[i];
      int count = counts[i];
      if (target instanceof byte[] a) {
        MemoryUtil.memByteBuffer(address, count).get(a, offset, count);
      } else if (target instanceof boolean[] a) {
        for (int k = 0; k < count; k++) a[offset + k] = MemoryUtil.memGetByte(address + k) != 0;
      } else if (target instanceof short[] a) {
        MemoryUtil.memShortBuffer(address, count).get(a, offset, count);
      } else if (target instanceof int[] a) {
        MemoryUtil.memIntBuffer(address, count).get(a, offset, count);
      } else if (target instanceof float[] a) {
        MemoryUtil.memFloatBuffer(address, count).get(a, offset, count);
      } else if (target instanceof long[] a) {
        MemoryUtil.memLongBuffer(address, count).get(a, offset, count);
      } else if (target instanceof Buffer b) {
        copyOut(address, b, offset, count);
      }
      MemoryUtil.nmemFree(address);
      targets[i] = null;
    }
    size = 0;
    FREE.set(this);
  }

  private static int shift(Buffer buffer) {
    if (buffer instanceof ByteBuffer) return 0;
    if (buffer instanceof ShortBuffer || buffer instanceof CharBuffer) return 1;
    if (buffer instanceof IntBuffer || buffer instanceof FloatBuffer) return 2;
    if (buffer instanceof LongBuffer || buffer instanceof DoubleBuffer) return 3;
    throw new IllegalArgumentException("Unsupported buffer " + buffer.getClass().getName());
  }

  private static void copyIn(Buffer buffer, long address) {
    int count = buffer.remaining();
    if (buffer instanceof ByteBuffer b) {
      MemoryUtil.memByteBuffer(address, count).put(b.duplicate());
    } else if (buffer instanceof ShortBuffer b) {
      MemoryUtil.memShortBuffer(address, count).put(b.duplicate());
    } else if (buffer instanceof CharBuffer b) {
      MemoryUtil.memCharBuffer(address, count).put(b.duplicate());
    } else if (buffer instanceof IntBuffer b) {
      MemoryUtil.memIntBuffer(address, count).put(b.duplicate());
    } else if (buffer instanceof FloatBuffer b) {
      MemoryUtil.memFloatBuffer(address, count).put(b.duplicate());
    } else if (buffer instanceof LongBuffer b) {
      MemoryUtil.memLongBuffer(address, count).put(b.duplicate());
    } else if (buffer instanceof DoubleBuffer b) {
      MemoryUtil.memDoubleBuffer(address, count).put(b.duplicate());
    }
  }

  private static void copyOut(long address, Buffer buffer, int position, int count) {
    if (buffer instanceof ByteBuffer b) {
      b.duplicate().position(position).put(MemoryUtil.memByteBuffer(address, count));
    } else if (buffer instanceof ShortBuffer b) {
      b.duplicate().position(position).put(MemoryUtil.memShortBuffer(address, count));
    } else if (buffer instanceof CharBuffer b) {
      b.duplicate().position(position).put(MemoryUtil.memCharBuffer(address, count));
    } else if (buffer instanceof IntBuffer b) {
      b.duplicate().position(position).put(MemoryUtil.memIntBuffer(address, count));
    } else if (buffer instanceof FloatBuffer b) {
      b.duplicate().position(position).put(MemoryUtil.memFloatBuffer(address, count));
    } else if (buffer instanceof LongBuffer b) {
      b.duplicate().position(position).put(MemoryUtil.memLongBuffer(address, count));
    } else if (buffer instanceof DoubleBuffer b) {
      b.duplicate().position(position).put(MemoryUtil.memDoubleBuffer(address, count));
    }
  }
}
