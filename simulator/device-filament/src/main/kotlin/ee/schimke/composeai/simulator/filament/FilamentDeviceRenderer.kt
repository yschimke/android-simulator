package ee.schimke.composeai.simulator.filament

import com.google.android.filament.Box
import com.google.android.filament.Camera
import com.google.android.filament.ColorGrading
import com.google.android.filament.Colors
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Filament
import com.google.android.filament.IndexBuffer
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.SurfaceOrientation
import com.google.android.filament.SwapChain
import com.google.android.filament.SwapChainFlags
import com.google.android.filament.Texture
import com.google.android.filament.TextureSampler
import com.google.android.filament.ToneMapper
import com.google.android.filament.VertexBuffer
import com.google.android.filament.View
import com.google.android.filament.Viewport
import ee.schimke.composeai.simulator.body.Bodies
import ee.schimke.composeai.simulator.body.Body
import ee.schimke.composeai.simulator.body.DeviceRenderer
import ee.schimke.composeai.simulator.body.DeviceScene
import ee.schimke.composeai.simulator.body.Display
import ee.schimke.composeai.simulator.body.Mesh
import ee.schimke.composeai.simulator.body.MeshPart
import ee.schimke.composeai.simulator.body.Role
import ee.schimke.composeai.simulator.body.Surface
import java.awt.Color
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.pow

/**
 * The 3D device view's [DeviceRenderer]: Filament's OpenGL backend, headless (filament-jni's EGL
 * platform), into an offscreen swap chain the picture is read back from, top row first, into an
 * image the window draws as it draws an app's frames.
 *
 * Filament is single-threaded per engine: every call runs on this renderer's own thread, and
 * [render] waits for it. A body's mesh is built once per body and hinge angle; the device's frame
 * is uploaded only when its version changes, as RGBA bytes straight from the frame's pixels (a
 * `TYPE_INT_RGB` frame's red and blue are swapped back by the texture's swizzle).
 *
 * Lighting is a product shot's: a studio environment made here (a soft gradient from a bright
 * ceiling to a dark floor, with two softboxes), which the metals and glass reflect, and a key light
 * from above the camera's left.
 */
class FilamentDeviceRenderer : DeviceRenderer {
  private val thread: ExecutorService = Executors.newSingleThreadExecutor {
    Thread(it, "device-filament").apply { isDaemon = true }
  }
  private val inline = Executor(Runnable::run)

  private lateinit var engine: Engine
  private lateinit var renderer: Renderer
  private lateinit var scene: Scene
  private lateinit var view: View
  private lateinit var camera: Camera
  private var cameraEntity = 0
  private lateinit var bodyMaterial: Material
  private lateinit var screenMaterial: Material
  private lateinit var environment: Texture
  private lateinit var black: Texture
  private var sun = 0
  /**
   * The screen's sampler: trilinear over the frame's mip chain, and anisotropic, so a frame shown
   * smaller than its pixels, and at an angle, reads as text rather than skipped texels. Created
   * once Filament is loaded: its constructor is native.
   */
  private val screenSampler by lazy {
    TextureSampler(
        TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
        TextureSampler.MagFilter.LINEAR,
        TextureSampler.WrapMode.CLAMP_TO_EDGE,
      )
      .apply { anisotropy = SCREEN_ANISOTROPY }
  }

  private var swapChain: SwapChain? = null
  private var swapWidth = 0
  private var swapHeight = 0
  private var readback: ByteBuffer? = null

  private var shown: Shown? = null
  private var screenTexture: Texture? = null
  private var screenSize = 0 to 0
  private var screenSwizzled = false
  private var screenVersion = Long.MIN_VALUE
  private var closed = false

  init {
    onThread { setUp() }
  }

  override fun render(
    scene: DeviceScene,
    screen: BufferedImage?,
    screenVersion: Long,
    width: Int,
    height: Int,
    background: Color,
  ): BufferedImage = onThread {
    check(!closed) { "the renderer is closed" }
    val w = max(1, width)
    val h = max(1, height)
    show(scene)
    upload(screen, screenVersion)
    frame(scene, w, h, background)
  }

  override fun describe(): Map<String, Any> = onThread {
    mapOf("renderer" to "filament", "backend" to engine.backend.name.lowercase())
  }

  override fun close() {
    runCatching {
      onThread {
        if (closed) return@onThread
        closed = true
        tearDown()
      }
    }
    thread.shutdown()
  }

  private fun <T> onThread(body: () -> T): T =
    try {
      thread.submit(body).get()
    } catch (e: java.util.concurrent.ExecutionException) {
      throw e.cause ?: e
    }

  // ---- set-up --------------------------------------------------------------------------------

  private fun setUp() {
    Filament.init()
    engine = Engine.create()
    renderer = engine.createRenderer()
    scene = engine.createScene()
    view = engine.createView()
    cameraEntity = EntityManager.get().create()
    camera = engine.createCamera(cameraEntity)
    // Unlit pixels (the screen) pass at their own brightness; lights are sized to that.
    camera.setExposure(1f)
    view.camera = camera
    view.scene = scene
    // Linear tone mapping at the color grading's highest precision: the screen shows the app's
    // frame in its own colors, and dark themes keep every step. The view is translucent over a
    // transparent clear, and the window's background is put behind it on readback, so it is
    // exactly the window's.
    view.isPostProcessingEnabled = true
    view.blendMode = View.BlendMode.TRANSLUCENT
    view.colorGrading =
      ColorGrading.Builder()
        .quality(ColorGrading.QualityLevel.ULTRA)
        .toneMapper(ToneMapper.Linear())
        .build(engine)
    view.dithering = View.Dithering.NONE
    view.setMultiSampleAntiAliasingOptions(
      View.MultiSampleAntiAliasingOptions().apply {
        enabled = true
        sampleCount = 4
      },
    )
    view.setShadowingEnabled(false)
    bodyMaterial = material("body.filamat")
    screenMaterial = material("screen.filamat")
    black = solidTexture(0, 0, 0)
    environment = studio()
    scene.indirectLight =
      IndirectLight.Builder()
        .reflections(environment)
        .irradiance(1, floatArrayOf(AMBIENT, AMBIENT, AMBIENT))
        .intensity(1f)
        .build(engine)
    sun = EntityManager.get().create()
    LightManager.Builder(LightManager.Type.DIRECTIONAL)
      .color(1f, 0.98f, 0.95f)
      .intensity(KEY_LUX)
      .direction(0.45f, -0.7f, -0.55f)
      .castShadows(false)
      .build(engine, sun)
    scene.addEntity(sun)
  }

  private fun material(name: String): Material {
    val bytes =
      checkNotNull(javaClass.getResourceAsStream(name)) { "no material $name" }
        .use { it.readBytes() }
    val buffer = ByteBuffer.allocateDirect(bytes.size).put(bytes).flip()
    return Material.Builder().payload(buffer, bytes.size).build(engine)
  }

  private fun solidTexture(r: Int, g: Int, b: Int): Texture {
    val texture =
      Texture.Builder()
        .width(1)
        .height(1)
        .levels(1)
        .sampler(Texture.Sampler.SAMPLER_2D)
        .format(Texture.InternalFormat.SRGB8_A8)
        .build(engine)
    val pixel = ByteBuffer.allocateDirect(4).put(r.toByte()).put(g.toByte()).put(b.toByte()).put(-1)
    texture.setImage(
      engine,
      0,
      Texture.PixelBufferDescriptor(pixel.flip(), Texture.Format.RGBA, Texture.Type.UBYTE),
    )
    return texture
  }

  /**
   * The studio the body is shot in, as a cube map with a mip chain for rough surfaces' blurrier
   * reflections: a ceiling that fades to a dark floor, a large softbox above and to the left (the
   * long highlight down a phone's band) and a strip light on the right.
   */
  private fun studio(): Texture {
    val size = STUDIO_SIZE
    val levels = Integer.numberOfTrailingZeros(size) + 1
    val texture =
      Texture.Builder()
        .width(size)
        .height(size)
        .levels(levels)
        .sampler(Texture.Sampler.SAMPLER_CUBEMAP)
        .format(Texture.InternalFormat.SRGB8_A8)
        .usage(Texture.Usage.DEFAULT or Texture.Usage.GEN_MIPMAPPABLE)
        .build(engine)
    val face = size * size * 4
    val bytes = ByteBuffer.allocateDirect(face * 6)
    for (f in 0 until 6) {
      for (y in 0 until size) {
        for (x in 0 until size) {
          val s = 2f * (x + 0.5f) / size - 1f
          val t = 2f * (y + 0.5f) / size - 1f
          // OpenGL's cube map faces, as Filament lays them out: +x, -x, +y, -y, +z, -z.
          val d =
            when (f) {
              0 -> floatArrayOf(1f, -t, -s)
              1 -> floatArrayOf(-1f, -t, s)
              2 -> floatArrayOf(s, 1f, t)
              3 -> floatArrayOf(s, -1f, -t)
              4 -> floatArrayOf(s, -t, 1f)
              else -> floatArrayOf(-s, -t, -1f)
            }
          val l = kotlin.math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
          val v = studioLight(d[0] / l, d[1] / l, d[2] / l)
          val c = (srgb(v) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
          bytes.put(c).put(c).put(c).put(-1)
        }
      }
    }
    bytes.flip()
    // The six faces as the layers of one upload, in that order.
    texture.setImage(
      engine,
      0,
      0,
      0,
      0,
      size,
      size,
      6,
      Texture.PixelBufferDescriptor(bytes, Texture.Format.RGBA, Texture.Type.UBYTE),
    )
    texture.generateMipmaps(engine)
    return texture
  }

  // ---- the body ------------------------------------------------------------------------------

  /** The entities, buffers and instances of the body on show, and what it was built from. */
  private class Shown(
    val body: Body,
    val hinge: Float,
    val turns: Int,
    val lit: Display?,
    val entities: IntArray,
    val buffers: List<Pair<VertexBuffer, IndexBuffer>>,
    val instances: List<MaterialInstance>,
    val screens: List<MaterialInstance>,
  )

  private fun show(next: DeviceScene) {
    shown
      ?.takeIf {
        it.body == next.body &&
          it.hinge == next.hingeDegrees &&
          it.turns == next.quarterTurns &&
          it.lit == next.lit?.display
      }
      ?.let {
        return
      }
    shown?.let(::destroy)
    val mesh = Bodies.mesh(next.body, next.hingeDegrees)
    val entities = IntArray(mesh.parts.size)
    val buffers = mutableListOf<Pair<VertexBuffer, IndexBuffer>>()
    val instances = mutableListOf<MaterialInstance>()
    val screens = mutableListOf<MaterialInstance>()
    for ((i, part) in mesh.parts.withIndex()) {
      val (vb, ib) = geometry(part)
      buffers += vb to ib
      val instance =
        if (part.role == Role.SCREEN) {
          // Only the screen in use shows the frame; the rest are dark glass.
          val lit = next.lit?.display == part.display
          screenMaterial.createInstance().also {
            it.setParameter("frame", if (lit) screenTexture ?: black else black, TextureSampler())
            it.setParameter("turned", if (lit && next.quarterTurns % 2 == 1) 1f else 0f)
            if (lit) screens += it
          }
        } else {
          bodyMaterial.createInstance().also { finish(it, part) }
        }
      instances += instance
      val entity = EntityManager.get().create()
      RenderableManager.Builder(1)
        .boundingBox(bounds(mesh))
        .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, vb, ib)
        .material(0, instance)
        .culling(false)
        .receiveShadows(false)
        .castShadows(false)
        .build(engine, entity)
      if (next.quarterTurns % 2 == 1) {
        // A quarter turn about z, column-major: counter-clockwise as the screen in use is seen.
        val s = next.turnSign.toFloat()
        val transforms = engine.transformManager
        transforms.create(entity)
        transforms.setTransform(
          transforms.getInstance(entity),
          floatArrayOf(0f, s, 0f, 0f, -s, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f),
        )
      }
      scene.addEntity(entity)
      entities[i] = entity
    }
    shown =
      Shown(
        next.body,
        next.hingeDegrees,
        next.quarterTurns,
        next.lit?.display,
        entities,
        buffers,
        instances,
        screens,
      )
  }

  private fun bounds(mesh: Mesh): Box {
    val min = mesh.min
    val max = mesh.max
    return Box(
      (min[0] + max[0]) / 2 * MM,
      (min[1] + max[1]) / 2 * MM,
      (min[2] + max[2]) / 2 * MM,
      (max[0] - min[0]) / 2 * MM,
      (max[1] - min[1]) / 2 * MM,
      (max[2] - min[2]) / 2 * MM,
    )
  }

  /** A part's vertices (metres, with their tangent frames, and UVs on a screen) and triangles. */
  private fun geometry(part: MeshPart): Pair<VertexBuffer, IndexBuffer> {
    val count = part.positions.size / 3
    val positions = floats(part.positions.size)
    for (p in part.positions) positions.putFloat(p * MM)
    positions.flip()
    val normals = floats(part.normals.size)
    for (n in part.normals) normals.putFloat(n)
    normals.flip()
    val tangents = floats(count * 4)
    SurfaceOrientation.Builder().vertexCount(count).normals(normals.asFloatBuffer()).build().apply {
      getQuatsAsFloat(tangents.asFloatBuffer())
      destroy()
    }
    val uvs = part.uvs
    val builder =
      VertexBuffer.Builder()
        .vertexCount(count)
        .bufferCount(if (uvs != null) 3 else 2)
        .attribute(
          VertexBuffer.VertexAttribute.POSITION,
          0,
          VertexBuffer.AttributeType.FLOAT3,
          0,
          12,
        )
        .attribute(
          VertexBuffer.VertexAttribute.TANGENTS,
          1,
          VertexBuffer.AttributeType.FLOAT4,
          0,
          16,
        )
    if (uvs != null) {
      builder.attribute(
        VertexBuffer.VertexAttribute.UV0,
        2,
        VertexBuffer.AttributeType.FLOAT2,
        0,
        8,
      )
    }
    val vb = builder.build(engine)
    vb.setBufferAt(engine, 0, positions)
    vb.setBufferAt(engine, 1, tangents)
    if (uvs != null) {
      val buffer = floats(uvs.size)
      for (uv in uvs) buffer.putFloat(uv)
      vb.setBufferAt(engine, 2, buffer.flip())
    }
    val indices = ByteBuffer.allocateDirect(part.indices.size * 4).order(ByteOrder.nativeOrder())
    for (index in part.indices) indices.putInt(index)
    val ib =
      IndexBuffer.Builder()
        .indexCount(part.indices.size)
        .bufferType(IndexBuffer.Builder.IndexType.UINT)
        .build(engine)
    ib.setBuffer(engine, indices.flip())
    return vb to ib
  }

  private fun floats(n: Int) = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())

  /**
   * The part's color and how it takes light: the metallic and roughness the body's table gives it,
   * with a clear coat on glass, ceramic and the cover glass over the front.
   */
  private fun finish(instance: MaterialInstance, part: MeshPart) {
    val c = part.color
    instance.setParameter("baseColor", Colors.RgbType.LINEAR, c[0], c[1], c[2])
    val coated =
      part.role == Role.GLASS || part.surface == Surface.GLASS || part.surface == Surface.CERAMIC
    val coat =
      when {
        !coated -> 0f
        part.surface == Surface.MATTE_GLASS -> 0.5f
        else -> 1f
      }
    instance.setParameter("metallic", part.metallic)
    instance.setParameter("roughness", part.roughness.coerceIn(MIN_ROUGHNESS, 1f))
    instance.setParameter("clearCoat", coat)
    instance.setParameter("clearCoatRoughness", if (coat > 0f) 0.03f else 0f)
  }

  private fun destroy(shown: Shown) {
    for (entity in shown.entities) {
      scene.removeEntities(intArrayOf(entity))
      engine.transformManager.destroy(entity)
      engine.destroyEntity(entity)
      EntityManager.get().destroy(entity)
    }
    for (instance in shown.instances) engine.destroyMaterialInstance(instance)
    for ((vb, ib) in shown.buffers) {
      engine.destroyVertexBuffer(vb)
      engine.destroyIndexBuffer(ib)
    }
  }

  // ---- the screen ----------------------------------------------------------------------------

  private fun upload(screen: BufferedImage?, version: Long) {
    val shown = shown ?: return
    if (screen == null) {
      if (screenTexture != null) {
        for (instance in shown.screens) instance.setParameter("frame", black, TextureSampler())
        engine.destroyTexture(screenTexture!!)
        screenTexture = null
        screenVersion = Long.MIN_VALUE
      }
      return
    }
    val swizzled = screen.type != BufferedImage.TYPE_INT_BGR
    val pixels =
      if (screen.type == BufferedImage.TYPE_INT_BGR || screen.type == BufferedImage.TYPE_INT_RGB) {
        (screen.raster.dataBuffer as DataBufferInt).data
      } else {
        // Anything else is drawn into an RGB copy first.
        BufferedImage(screen.width, screen.height, BufferedImage.TYPE_INT_RGB)
          .also { it.createGraphics().apply { drawImage(screen, 0, 0, null) }.dispose() }
          .let { (it.raster.dataBuffer as DataBufferInt).data }
      }
    val size = screen.width to screen.height
    var texture = screenTexture
    if (texture == null || size != screenSize || swizzled != screenSwizzled) {
      texture?.let(engine::destroyTexture)
      val builder =
        Texture.Builder()
          .width(screen.width)
          .height(screen.height)
          .levels(mipLevels(screen.width, screen.height))
          .sampler(Texture.Sampler.SAMPLER_2D)
          .format(Texture.InternalFormat.SRGB8_A8)
          .usage(Texture.Usage.DEFAULT or Texture.Usage.GEN_MIPMAPPABLE)
      // TYPE_INT_RGB's ints are 0x00RRGGBB: little-endian bytes B, G, R.
      if (swizzled) {
        builder.swizzle(
          Texture.Swizzle.CHANNEL_2,
          Texture.Swizzle.CHANNEL_1,
          Texture.Swizzle.CHANNEL_0,
          Texture.Swizzle.SUBSTITUTE_ONE,
        )
      } else {
        builder.swizzle(
          Texture.Swizzle.CHANNEL_0,
          Texture.Swizzle.CHANNEL_1,
          Texture.Swizzle.CHANNEL_2,
          Texture.Swizzle.SUBSTITUTE_ONE,
        )
      }
      texture = builder.build(engine)
      screenTexture = texture
      screenSize = size
      screenSwizzled = swizzled
      screenVersion = Long.MIN_VALUE
    }
    for (instance in shown.screens) instance.setParameter("frame", texture, screenSampler)
    if (version == screenVersion) return
    screenVersion = version
    val bytes = ByteBuffer.allocateDirect(pixels.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    bytes.asIntBuffer().put(pixels)
    texture.setImage(
      engine,
      0,
      Texture.PixelBufferDescriptor(bytes, Texture.Format.RGBA, Texture.Type.UBYTE),
    )
    texture.generateMipmaps(engine)
  }

  /** A full mip chain for a [w] by [h] texture: down to one texel. */
  private fun mipLevels(w: Int, h: Int) = 32 - Integer.numberOfLeadingZeros(maxOf(w, h, 1))

  // ---- a frame -------------------------------------------------------------------------------

  private fun frame(scene: DeviceScene, width: Int, height: Int, background: Color): BufferedImage {
    if (swapChain == null || width != swapWidth || height != swapHeight) {
      swapChain?.let(engine::destroySwapChain)
      swapChain =
        engine.createSwapChain(
          width,
          height,
          SwapChainFlags.CONFIG_READABLE or SwapChainFlags.CONFIG_TRANSPARENT,
        )
      swapWidth = width
      swapHeight = height
      readback = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
    }
    val chain = swapChain!!
    val target = readback!!
    view.viewport = Viewport(0, 0, width, height)
    val c = scene.camera(width, height)
    camera.setProjection(
      c.fovY,
      width.toDouble() / height,
      c.near * MM,
      c.far * MM,
      Camera.Fov.VERTICAL,
    )
    camera.lookAt(
      c.eye[0] * MM,
      c.eye[1] * MM,
      c.eye[2] * MM,
      c.target[0] * MM,
      c.target[1] * MM,
      c.target[2] * MM,
      c.up[0],
      c.up[1],
      c.up[2],
    )
    renderer.clearOptions =
      Renderer.ClearOptions().apply {
        clear = true
        setClearColor(0.0, 0.0, 0.0, 0.0)
      }
    val done = CountDownLatch(1)
    var began = false
    for (attempt in 0 until FRAME_ATTEMPTS) {
      if (renderer.beginFrame(chain, 0L)) {
        began = true
        break
      }
      engine.flushAndWait()
    }
    check(began) { "Filament skipped every frame" }
    renderer.render(view)
    target.clear()
    renderer.readPixels(
      0,
      0,
      width,
      height,
      Texture.PixelBufferDescriptor(
        target,
        Texture.Format.RGBA,
        Texture.Type.UBYTE,
        1,
        0,
        0,
        width,
        inline,
      ) {
        done.countDown()
      },
    )
    renderer.endFrame()
    engine.flushAndWait()
    check(done.await(READBACK_TIMEOUT_S, TimeUnit.SECONDS)) { "Filament's readback never came" }
    // Bytes R, G, B, A: little-endian ints 0xAABBGGRR, TYPE_INT_BGR's layout (alpha unused).
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_BGR)
    target.rewind()
    val pixels = (image.raster.dataBuffer as DataBufferInt).data
    target.asIntBuffer().get(pixels)
    // Premultiplied RGBA over the background: out = color + background × (1 − alpha).
    val br = background.red
    val bg = background.green
    val bb = background.blue
    for (i in pixels.indices) {
      val p = pixels[i]
      val keep = 255 - (p ushr 24)
      if (keep == 0) continue
      val r = (p and 0xff) + (br * keep + 127) / 255
      val g = (p ushr 8 and 0xff) + (bg * keep + 127) / 255
      val b = (p ushr 16 and 0xff) + (bb * keep + 127) / 255
      pixels[i] = (minOf(b, 255) shl 16) or (minOf(g, 255) shl 8) or minOf(r, 255)
    }
    return image
  }

  private fun tearDown() {
    shown?.let(::destroy)
    shown = null
    screenTexture?.let(engine::destroyTexture)
    screenTexture = null
    swapChain?.let(engine::destroySwapChain)
    swapChain = null
    scene.indirectLight?.let(engine::destroyIndirectLight)
    engine.destroyTexture(environment)
    engine.destroyTexture(black)
    engine.destroyEntity(sun)
    EntityManager.get().destroy(sun)
    engine.destroyMaterial(bodyMaterial)
    engine.destroyMaterial(screenMaterial)
    engine.destroyCameraComponent(cameraEntity)
    EntityManager.get().destroy(cameraEntity)
    engine.destroyView(view)
    engine.destroyScene(scene)
    engine.destroyRenderer(renderer)
    engine.destroy()
  }

  companion object {
    /** The body's millimetres in Filament's metres. */
    private const val MM = 0.001f
    private const val STUDIO_SIZE = 128
    /** Enough for a screen seen at a steep angle; GL caps it at what the driver allows. */
    private const val SCREEN_ANISOTROPY = 8f
    /**
     * Filament's GGX clamps lower roughness anyway; this keeps mirror metals' highlights wide
     * enough to read.
     */
    private const val MIN_ROUGHNESS = 0.06f
    private const val AMBIENT = 0.35f
    private const val KEY_LUX = 1.6f
    private const val FRAME_ATTEMPTS = 20
    private const val READBACK_TIMEOUT_S = 10L

    /**
     * The studio's light from direction ([x], [y], [z]), y up, z towards the camera's default side.
     */
    internal fun studioLight(x: Float, y: Float, z: Float): Float {
      // Floor to ceiling: dark grey below the horizon, rising to a bright ceiling.
      val sky = if (y >= 0) 0.55f + 0.35f * y else 0.55f + 0.45f * y
      // A large softbox up and to the left of the camera.
      val box = softbox(x, y, z, -0.45f, 0.65f, 0.6f, 0.82f)
      // A strip light at the right, low and wide.
      val strip = softbox(x, y, z, 0.9f, 0.15f, 0.4f, 0.9f)
      return (sky + box + 0.7f * strip).coerceIn(0f, 1f)
    }

    private fun softbox(
      x: Float,
      y: Float,
      z: Float,
      bx: Float,
      by: Float,
      bz: Float,
      cos: Float,
    ): Float {
      val l = kotlin.math.sqrt(bx * bx + by * by + bz * bz)
      val d = (x * bx + y * by + z * bz) / l
      return ((d - cos) / (1f - cos)).coerceIn(0f, 1f).pow(0.5f)
    }

    private fun srgb(v: Float): Float =
      if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
  }
}
