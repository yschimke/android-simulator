package ee.schimke.composeai.simulator.gl;

import android.opengl.GLES20;
import java.nio.IntBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Java's {@code GLES20} with no GPU behind it, for a thread with no host OpenGL ES context current
 * ({@link HostGl}): a renderer's setup finds an OpenGL ES 2.0 implementation and its draw calls do
 * nothing. Names it generates (buffers, textures, framebuffers, renderbuffers, shaders, programs)
 * are distinct, shaders compile and programs link, a uniform or attribute has a location, a
 * framebuffer is complete, and {@code glGetString} and {@code glGetIntegerv} answer as a small GPU
 * does. Robolectric's shadow answered a few of these; the rest returned null or zero, and libGDX's
 * {@code onSurfaceCreated} failed parsing a null {@code GL_VERSION}.
 *
 * <p>{@code SimulatorShadowGLES20} (generated) falls back to each method here by name and
 * signature; every other call does nothing and answers zero.
 */
public final class NoGpuGles {

  private NoGpuGles() {}

  private static final AtomicInteger NEXT = new AtomicInteger(1);

  /** Each program's uniform and attribute locations, by name. */
  private static final Map<Integer, Map<String, Integer>> LOCATIONS = new ConcurrentHashMap<>();

  public static String glGetString(int name) {
    return switch (name) {
      case GLES20.GL_VENDOR -> "android-simulator";
      case GLES20.GL_RENDERER -> "android-simulator (no GPU)";
      case GLES20.GL_VERSION -> "OpenGL ES 2.0 android-simulator";
      case GLES20.GL_SHADING_LANGUAGE_VERSION -> "OpenGL ES GLSL ES 1.00";
      case GLES20.GL_EXTENSIONS -> "";
      default -> null;
    };
  }

  public static void glGetIntegerv(int name, int[] params, int offset) {
    integer(name, params, offset);
  }

  public static void glGetIntegerv(int name, IntBuffer params) {
    int[] value = new int[2];
    integer(name, value, 0);
    params.put(params.position(), value[0]);
    if (name == GLES20.GL_MAX_VIEWPORT_DIMS && params.remaining() > 1) {
      params.put(params.position() + 1, value[1]);
    }
  }

  private static void integer(int name, int[] params, int offset) {
    switch (name) {
      case GLES20.GL_MAX_TEXTURE_SIZE, GLES20.GL_MAX_RENDERBUFFER_SIZE -> params[offset] = 4096;
      case GLES20.GL_MAX_CUBE_MAP_TEXTURE_SIZE -> params[offset] = 4096;
      case GLES20.GL_MAX_VIEWPORT_DIMS -> {
        params[offset] = 4096;
        if (params.length > offset + 1) params[offset + 1] = 4096;
      }
      case GLES20.GL_MAX_TEXTURE_IMAGE_UNITS,
          GLES20.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS,
          GLES20.GL_MAX_VERTEX_TEXTURE_IMAGE_UNITS ->
          params[offset] = 16;
      case GLES20.GL_MAX_VERTEX_ATTRIBS -> params[offset] = 16;
      case GLES20.GL_MAX_VERTEX_UNIFORM_VECTORS -> params[offset] = 256;
      case GLES20.GL_MAX_FRAGMENT_UNIFORM_VECTORS -> params[offset] = 224;
      case GLES20.GL_MAX_VARYING_VECTORS -> params[offset] = 15;
      case GLES20.GL_RED_BITS, GLES20.GL_GREEN_BITS, GLES20.GL_BLUE_BITS, GLES20.GL_ALPHA_BITS ->
          params[offset] = 8;
      case GLES20.GL_DEPTH_BITS -> params[offset] = 24;
      case GLES20.GL_STENCIL_BITS -> params[offset] = 8;
      default -> params[offset] = 0;
    }
  }

  public static void glGenBuffers(int n, int[] names, int offset) {
    generate(n, names, offset);
  }

  public static void glGenBuffers(int n, IntBuffer names) {
    generate(n, names);
  }

  public static void glGenTextures(int n, int[] names, int offset) {
    generate(n, names, offset);
  }

  public static void glGenTextures(int n, IntBuffer names) {
    generate(n, names);
  }

  public static void glGenFramebuffers(int n, int[] names, int offset) {
    generate(n, names, offset);
  }

  public static void glGenFramebuffers(int n, IntBuffer names) {
    generate(n, names);
  }

  public static void glGenRenderbuffers(int n, int[] names, int offset) {
    generate(n, names, offset);
  }

  public static void glGenRenderbuffers(int n, IntBuffer names) {
    generate(n, names);
  }

  public static int glCreateShader(int type) {
    return NEXT.getAndIncrement();
  }

  public static int glCreateProgram() {
    int program = NEXT.getAndIncrement();
    LOCATIONS.put(program, new ConcurrentHashMap<>());
    return program;
  }

  public static void glDeleteProgram(int program) {
    LOCATIONS.remove(program);
  }

  public static void glGetShaderiv(int shader, int name, int[] params, int offset) {
    params[offset] = status(name);
  }

  public static void glGetShaderiv(int shader, int name, IntBuffer params) {
    params.put(params.position(), status(name));
  }

  public static void glGetProgramiv(int program, int name, int[] params, int offset) {
    params[offset] = status(name);
  }

  public static void glGetProgramiv(int program, int name, IntBuffer params) {
    params.put(params.position(), status(name));
  }

  /** Compiled, linked and valid; no info log, and no active uniforms or attributes to list. */
  private static int status(int name) {
    return switch (name) {
      case GLES20.GL_COMPILE_STATUS,
          GLES20.GL_LINK_STATUS,
          GLES20.GL_VALIDATE_STATUS,
          GLES20.GL_DELETE_STATUS ->
          GLES20.GL_TRUE;
      default -> 0;
    };
  }

  public static String glGetShaderInfoLog(int shader) {
    return "";
  }

  public static String glGetProgramInfoLog(int program) {
    return "";
  }

  public static int glGetUniformLocation(int program, String name) {
    return location(program, name);
  }

  public static int glGetAttribLocation(int program, String name) {
    return location(program, name);
  }

  /** A location for [name] in [program], the same each time it is asked. */
  private static int location(int program, String name) {
    Map<String, Integer> locations = LOCATIONS.computeIfAbsent(program, p -> new ConcurrentHashMap<>());
    return locations.computeIfAbsent(name, n -> locations.size());
  }

  public static int glCheckFramebufferStatus(int target) {
    return GLES20.GL_FRAMEBUFFER_COMPLETE;
  }

  public static boolean glIsProgram(int program) {
    return LOCATIONS.containsKey(program);
  }

  private static void generate(int n, int[] names, int offset) {
    for (int i = 0; i < n; i++) names[offset + i] = NEXT.getAndIncrement();
  }

  private static void generate(int n, IntBuffer names) {
    int position = names.position();
    for (int i = 0; i < n; i++) names.put(position + i, NEXT.getAndIncrement());
  }
}
