package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RecordingCanvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import java.util.HashMap;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * {@link SoftwareRenderNodes#draw} in a real sandbox: a render node reaches a software (bitmap)
 * canvas, where {@code Canvas.drawRenderNode} itself throws, at its position and under the
 * canvas's transform.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class SoftwareRenderNodesTest {

  /** A 20x10 node at (30, 40) filled red, as the runtime's cached layer is. */
  private static RenderNode redLayer() {
    RenderNode node = new RenderNode("layer");
    node.setPosition(30, 40, 50, 50);
    RecordingCanvas recording = node.beginRecording();
    recording.drawColor(Color.RED);
    node.endRecording();
    return node;
  }

  @Test
  public void theFrameworkRefusesASoftwareCanvas() {
    Canvas canvas = new Canvas(Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888));
    assertThrows(IllegalArgumentException.class, () -> canvas.drawRenderNode(redLayer()));
  }

  @Test
  public void drawsTheNodeOntoASoftwareCanvasAtItsPosition() {
    Bitmap bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(bitmap);
    canvas.drawColor(Color.BLUE);

    SoftwareRenderNodes.draw(canvas, redLayer());

    assertEquals(Color.RED, bitmap.getPixel(35, 45));
    assertEquals(Color.RED, bitmap.getPixel(49, 49));
    // Outside the node the earlier content is kept, not cleared.
    assertEquals(Color.BLUE, bitmap.getPixel(10, 10));
    assertEquals(Color.BLUE, bitmap.getPixel(55, 45));
  }

  @Test
  public void appliesTheCanvasTransform() {
    Bitmap bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(bitmap);
    canvas.drawColor(Color.BLUE);
    canvas.translate(20, -20);

    SoftwareRenderNodes.draw(canvas, redLayer());

    assertEquals(Color.RED, bitmap.getPixel(55, 25));
    assertEquals(Color.BLUE, bitmap.getPixel(35, 45));
    // The canvas keeps its own matrix afterwards.
    canvas.drawColor(Color.BLUE);
    assertEquals(Color.BLUE, bitmap.getPixel(55, 25));
  }

  /** A 60x60 node at (20, 20), its left half red and its right half blue, blurred. */
  private static RenderNode blurredHalves() {
    RenderNode node = new RenderNode("haze");
    node.setPosition(20, 20, 80, 80);
    RecordingCanvas recording = node.beginRecording();
    recording.drawColor(Color.BLUE);
    recording.clipRect(0, 0, 30, 60);
    recording.drawColor(Color.RED);
    node.endRecording();
    node.setRenderEffect(RenderEffect.createBlurEffect(8, 8, Shader.TileMode.CLAMP));
    return node;
  }

  /**
   * A display list takes a node as pixels drawn by the hardware renderer, under its clip: its
   * effect (Haze's blur) reaches the frontend, where Compose's software path drew the content
   * sharp.
   */
  @Test
  public void aDisplayListRecordsANodeAsARasterWithItsEffect() throws Exception {
    DisplayLists.Images images = new DisplayLists.Images();
    DisplayListCanvas recorder = new DisplayListCanvas(100, 100, images);
    recorder.clipRect(10, 30, 90, 70);

    SoftwareRenderNodes.draw(recorder, blurredHalves());

    JSONArray ops = recorder.ops();
    JSONArray raster = ops.getJSONArray(ops.length() - 1);
    assertEquals("raster", raster.getString(0));
    // Cut to the clip, not the whole canvas.
    assertEquals(10, raster.getInt(1));
    assertEquals(30, raster.getInt(2));
    assertEquals(80, raster.getInt(3));
    assertEquals(40, raster.getInt(4));

    JSONObject frame =
        new JSONObject()
            .put("format", DisplayLists.FORMAT)
            .put("width", 100)
            .put("height", 100)
            .put("images", images.drain())
            .put("ops", ops);
    Bitmap replayed = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
    DisplayLists.replay(new JSONObject(frame.toString()), new Canvas(replayed), new HashMap<>());
    // Far from the seam, the halves' own colors; at it, the blur mixes them.
    int red = replayed.getPixel(30, 50);
    assertTrue("red: " + Integer.toHexString(red), Color.red(red) > 200 && Color.blue(red) < 60);
    int seam = replayed.getPixel(50, 50);
    assertTrue("blurred at the seam: " + Integer.toHexString(seam), Color.red(seam) > 40);
    assertTrue("blurred at the seam: " + Integer.toHexString(seam), Color.blue(seam) > 40);
    // Outside the clip, nothing.
    assertEquals(0, replayed.getPixel(50, 20));
  }

  @Test
  public void aDisplayListRastersARuntimeShaderThroughTheHardwareRenderer() throws Exception {
    DisplayLists.Images images = new DisplayLists.Images();
    DisplayListCanvas recorder = new DisplayListCanvas(100, 100, images);
    Paint paint = new Paint();
    // AGSL: a software canvas refuses it ("Software rendering doesn't support RuntimeShader").
    paint.setShader(
        new RuntimeShader("half4 main(float2 p) { return p.x < 50 ? half4(1,0,0,1) : half4(0,0,1,1); }"));

    recorder.drawRect(20, 20, 80, 80, paint);

    JSONArray ops = recorder.ops();
    JSONArray raster = ops.getJSONArray(ops.length() - 1);
    assertEquals("raster", raster.getString(0));
    JSONObject frame =
        new JSONObject()
            .put("format", DisplayLists.FORMAT)
            .put("width", 100)
            .put("height", 100)
            .put("images", images.drain())
            .put("ops", ops);
    Bitmap replayed = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
    DisplayLists.replay(new JSONObject(frame.toString()), new Canvas(replayed), new HashMap<>());
    assertEquals(Color.RED, replayed.getPixel(30, 50));
    assertEquals(Color.BLUE, replayed.getPixel(70, 50));
    assertEquals(0, replayed.getPixel(10, 50));
  }

  /** Stands in for Compose's {@code GraphicsLayer}: only its {@code getRenderEffect()} is read. */
  public static final class Layer {
    private final Object effect;

    Layer(Object effect) {
      this.effect = effect;
    }

    public Object getRenderEffect() {
      return effect;
    }
  }

  @Test
  public void onlyALayerWithAnEffectIsDrawnThroughItsNodeIntoADisplayList() {
    DisplayListCanvas recorder = new DisplayListCanvas(10, 10, new DisplayLists.Images());
    Canvas bitmap = new Canvas(Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888));
    Object effect = new Object();

    assertTrue(SoftwareRenderNodes.layerHardware(recorder, new Layer(effect)));
    assertFalse(SoftwareRenderNodes.layerHardware(recorder, new Layer(null)));
    assertFalse(SoftwareRenderNodes.layerHardware(recorder, new Object()));
    assertFalse(SoftwareRenderNodes.layerHardware(recorder, null));
    // Another software canvas keeps Compose's software path.
    assertFalse(SoftwareRenderNodes.layerHardware(bitmap, new Layer(effect)));
  }
}
