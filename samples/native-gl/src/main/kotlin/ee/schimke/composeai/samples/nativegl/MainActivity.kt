package ee.schimke.composeai.samples.nativegl

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView

/**
 * A game engine's activity, as Unity's player builds one: a [SurfaceView] filling a frame layout,
 * its surface handed to native code that draws into it from a thread of its own, and touches
 * forwarded to the engine. The label over it shows the renderer the engine got and its frames.
 */
class MainActivity : Activity() {
  private val main = Handler(Looper.getMainLooper())
  private lateinit var label: TextView

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    // What an engine checks before it asks EGL for an OpenGL ES 3 context, as Unity's player does.
    val glEs = getSystemService(android.app.ActivityManager::class.java).deviceConfigurationInfo
    Log.i(TAG, "device OpenGL ES version 0x${Integer.toHexString(glEs.reqGlEsVersion)}")
    // What a native mixer (Wwise) sizes its output stream from, before it opens one.
    val audio = getSystemService(android.media.AudioManager::class.java)
    val rate = audio.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
    val burst = audio.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
    if (rate != null && burst != null) {
      Log.i(TAG, "PASS audio output: $rate Hz, $burst frames per buffer")
    } else {
      Log.e(TAG, "FAIL audio output: sample rate $rate, frames per buffer $burst")
    }
    val loaded = NativeLoader.load(applicationInfo.nativeLibraryDir)
    label =
      TextView(this).apply {
        setTextColor(Color.WHITE)
        textSize = 16f
        setPadding(24, 24, 24, 24)
        text = if (loaded) "Starting the engine…" else "The engine did not load"
      }
    val view = SurfaceView(this)
    if (loaded) {
      view.holder.addCallback(
        object : SurfaceHolder.Callback {
          override fun surfaceCreated(holder: SurfaceHolder) {}

          override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            Log.i(TAG, "surface ${width}x$height")
            Renderer.surfaceChanged(holder.surface)
          }

          override fun surfaceDestroyed(holder: SurfaceHolder) {
            Renderer.surfaceChanged(null)
          }
        },
      )
      view.setOnTouchListener { _, event ->
        if (event.actionMasked == MotionEvent.ACTION_UP) Renderer.touch()
        true
      }
    }
    setContentView(
      FrameLayout(this).apply {
        addView(view)
        addView(label, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
      },
    )
    if (loaded) main.post(::update)
  }

  private fun update() {
    label.text = "${Renderer.renderer()}\n${Renderer.frames()} frames"
    main.postDelayed(::update, 500)
  }

  override fun onDestroy() {
    main.removeCallbacksAndMessages(null)
    super.onDestroy()
  }

  private companion object {
    const val TAG = "NativeGlSample"
  }
}
