package ee.schimke.composeai.samples.nativegl

/** The loader library: opens the engine from [load]'s directory and runs its `JNI_OnLoad`. */
object NativeLoader {
  init {
    System.loadLibrary("nativeglmain")
  }

  @JvmStatic external fun load(nativeLibraryDir: String): Boolean
}

/** The engine's methods, registered by its `JNI_OnLoad` (no `Java_` symbols), as Unity's are. */
object Renderer {
  @JvmStatic external fun surfaceChanged(surface: android.view.Surface?)

  @JvmStatic external fun touch()

  @JvmStatic external fun frames(): Int

  @JvmStatic external fun renderer(): String

  /** A message from the engine's thread, delivered by the main thread's native looper. */
  @JvmStatic
  fun onEngineMessage(frames: Int) {
    val main = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
    if (main) android.util.Log.i(TAG, "PASS main looper: the engine's message after $frames frames")
    else android.util.Log.e(TAG, "FAIL main looper: the engine's message on another thread")
  }

  private const val TAG = "NativeGlSample"
}
