package ee.schimke.composeai.samples.gl

import android.app.Activity
import android.graphics.Color
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * A [GLSurfaceView] on OpenGL ES 2: clears to blue and draws a yellow triangle with a shader
 * program, and shows the `GL_RENDERER` it got. Logs `GlSample: PASS …` once a frame is drawn.
 */
class MainActivity : Activity() {
  private lateinit var view: GLSurfaceView

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val label =
      TextView(this).apply {
        setTextColor(Color.WHITE)
        textSize = 16f
        setPadding(24, 24, 24, 24)
      }
    view =
      GLSurfaceView(this).apply {
        setEGLContextClientVersion(2)
        setRenderer(Triangle { renderer -> runOnUiThread { label.text = renderer } })
      }
    setContentView(
      FrameLayout(this).apply {
        addView(view)
        addView(label, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
      },
    )
  }

  override fun onResume() {
    super.onResume()
    view.onResume()
  }

  override fun onPause() {
    view.onPause()
    super.onPause()
  }

  private class Triangle(private val onRenderer: (String) -> Unit) : GLSurfaceView.Renderer {
    private var program = 0
    private var frames = 0
    private lateinit var vertices: FloatBuffer

    override fun onSurfaceCreated(gl: GL10, config: EGLConfig) {
      val renderer = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()
      val version = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
      Log.i(TAG, "renderer $renderer, $version")
      onRenderer("$renderer\n$version")
      program = GLES20.glCreateProgram()
      GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX))
      GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
      GLES20.glBindAttribLocation(program, 0, "position")
      GLES20.glLinkProgram(program)
      val linked = IntArray(1)
      GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
      if (linked[0] != GLES20.GL_TRUE) {
        Log.e(TAG, "FAIL link: ${GLES20.glGetProgramInfoLog(program)}")
      }
      vertices =
        ByteBuffer.allocateDirect(6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
          put(floatArrayOf(-0.6f, -0.4f, 0.6f, -0.4f, 0f, 0.6f))
          position(0)
        }
    }

    private fun shader(type: Int, source: String): Int {
      val shader = GLES20.glCreateShader(type)
      GLES20.glShaderSource(shader, source)
      GLES20.glCompileShader(shader)
      val compiled = IntArray(1)
      GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
      if (compiled[0] != GLES20.GL_TRUE) {
        Log.e(TAG, "FAIL compile: ${GLES20.glGetShaderInfoLog(shader)}")
      }
      return shader
    }

    override fun onSurfaceChanged(gl: GL10, width: Int, height: Int) {
      GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10) {
      GLES20.glClearColor(0f, 0f, 1f, 1f)
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
      GLES20.glUseProgram(program)
      GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, vertices)
      GLES20.glEnableVertexAttribArray(0)
      GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
      val error = GLES20.glGetError()
      if (++frames == 10) {
        if (error == GLES20.GL_NO_ERROR) Log.i(TAG, "PASS 10 frames drawn")
        else Log.e(TAG, "FAIL glGetError 0x${error.toString(16)}")
      }
    }
  }

  private companion object {
    const val TAG = "GlSample"
    const val VERTEX =
      "attribute vec2 position;\nvoid main() { gl_Position = vec4(position, 0.0, 1.0); }\n"
    const val FRAGMENT =
      "precision mediump float;\nvoid main() { gl_FragColor = vec4(1.0, 1.0, 0.0, 1.0); }\n"
  }
}
