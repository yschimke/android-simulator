package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Parcel;
import android.os.Parcelable;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** {@code android-values/1}: an intent and its extras, through JSON and back, typed. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AndroidValuesTest {

  @Test
  public void anIntentCrossesWithEveryField() throws Exception {
    Intent intent =
        new Intent("com.example.OPEN")
            .setDataAndType(Uri.parse("chat://thread/ada"), "text/plain")
            .setComponent(new ComponentName("com.example.chat", "com.example.chat.Main"))
            .addCategory(Intent.CATEGORY_DEFAULT)
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .setIdentifier("thread-7");
    JSONObject json = AndroidValues.intent(intent);
    assertEquals("com.example.OPEN", json.getString("action"));
    assertEquals("chat://thread/ada", json.getString("data"));
    assertEquals("com.example.chat.Main", json.getJSONObject("component").getString("class"));
    // Sorted, so the same intent always reads the same.
    assertEquals(
        "[\"android.intent.category.BROWSABLE\",\"android.intent.category.DEFAULT\"]",
        json.getJSONArray("categories").toString());
    Intent back = AndroidValues.intent(json);
    assertTrue(intent.filterEquals(back));
    assertEquals(intent.getFlags(), back.getFlags());
    assertNull(back.getExtras());
  }

  @Test
  public void extrasKeepTheirTypes() throws Exception {
    Bundle nested = new Bundle();
    nested.putString("who", "Grace");
    ArrayList<String> names = new ArrayList<>(List.of("a", "b"));
    ArrayList<Integer> numbers = new ArrayList<>(List.of(1, 2));
    Intent intent =
        new Intent("com.example.OPEN")
            .putExtra("s", "text")
            .putExtra("i", 7)
            .putExtra("l", 1L << 40)
            .putExtra("z", true)
            .putExtra("f", 1.5f)
            .putExtra("d", 2.25)
            .putExtra("b", new byte[] {1, 2, 3})
            .putExtra("s[]", new String[] {"x", null})
            .putExtra("i[]", new int[] {4, 5})
            .putExtra("u", Uri.parse("content://media/1"))
            .putExtra("bundle", nested)
            .putExtra("intent", new Intent("com.example.INNER").putExtra("n", 1))
            .putStringArrayListExtra("sl", names)
            .putIntegerArrayListExtra("il", numbers)
            .putExtra("c", (CharSequence) new StringBuilder("chars"))
            .putExtra("parcelable", new ComponentName("com.example", "com.example.X"))
            .putExtra("h", (short) -2)
            .putExtra("y", (byte) 9)
            .putExtra("parcel", new java.util.Date(5));
    JSONObject json = AndroidValues.intent(intent);
    JSONObject extras = json.getJSONObject("extras");
    assertEquals("[\"i\",7]", extras.getJSONArray("i").toString());
    assertEquals("[\"l\",1099511627776]", extras.getJSONArray("l").toString());
    assertEquals("[\"h\",-2]", extras.getJSONArray("h").toString());
    assertEquals("[\"y\",9]", extras.getJSONArray("y").toString());
    assertEquals("parcelable", extras.getJSONArray("parcelable").getString(0));
    assertEquals(
        "android.content.ComponentName",
        extras.getJSONArray("parcelable").getJSONObject(1).getString("class"));
    assertEquals("parcel", extras.getJSONArray("parcel").getString(0));
    // Through text, as it crosses the bus.
    Bundle back = AndroidValues.intent(new JSONObject(json.toString())).getExtras();
    assertEquals("text", back.getString("s"));
    assertEquals(7, back.getInt("i"));
    assertEquals(1L << 40, back.getLong("l"));
    assertTrue(back.getBoolean("z"));
    assertEquals(1.5f, back.getFloat("f"), 0f);
    assertEquals(2.25, back.getDouble("d"), 0);
    assertArrayEquals(new byte[] {1, 2, 3}, back.getByteArray("b"));
    assertArrayEquals(new String[] {"x", null}, back.getStringArray("s[]"));
    assertArrayEquals(new int[] {4, 5}, back.getIntArray("i[]"));
    assertEquals(Uri.parse("content://media/1"), back.getParcelable("u", Uri.class));
    assertEquals("Grace", back.getBundle("bundle").getString("who"));
    Intent inner = back.getParcelable("intent", Intent.class);
    assertEquals("com.example.INNER", inner.getAction());
    assertEquals(1, inner.getIntExtra("n", 0));
    assertEquals(names, back.getStringArrayList("sl"));
    assertEquals(numbers, back.getIntegerArrayList("il"));
    assertEquals("chars", back.getCharSequence("c").toString());
    assertEquals(
        new ComponentName("com.example", "com.example.X"),
        back.getParcelable("parcelable", ComponentName.class));
    assertEquals(-2, back.getShort("h"));
    assertEquals(9, back.getByte("y"));
    assertEquals(new java.util.Date(5), back.getSerializable("parcel", java.util.Date.class));
  }

  /**
   * A parcelable whose first parcel has no binder-wire form, as one holding a file descriptor
   * would on a device (Robolectric writes a descriptor as a plain int); its second, the
   * marshalled one, is empty.
   */
  public static final class Unwired implements Parcelable {
    private boolean written;

    @Override
    public int describeContents() {
      return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
      if (!written) {
        written = true;
        throw new IllegalArgumentException("a parcel item of a descriptor has no binder-wire form");
      }
    }

    public static final Creator<Unwired> CREATOR =
        new Creator<Unwired>() {
          @Override
          public Unwired createFromParcel(Parcel source) {
            return new Unwired();
          }

          @Override
          public Unwired[] newArray(int size) {
            return new Unwired[size];
          }
        };
  }

  @Test
  public void aParcelableWithNoWireFormIsMarshalledUnderOneTag() throws Exception {
    JSONObject extras =
        AndroidValues.intent(new Intent("com.example.FD").putExtra("fd", new Unwired()))
            .getJSONObject("extras");
    assertEquals(2, extras.getJSONArray("fd").length());
    assertEquals("parcel", extras.getJSONArray("fd").getString(0));
  }

  @Test
  public void aBinderExtraCrossesAsItsRef() throws Exception {
    Binder binder = new Binder();
    Bundle bundle = new Bundle();
    bundle.putBinder("cb", binder);
    JSONObject json = new JSONObject(AndroidValues.bundle(bundle).toString());
    assertEquals("binder", json.getJSONArray("cb").getString(0));
    assertTrue(json.getJSONArray("cb").getJSONObject(1).has("life"));
    assertSame(binder, AndroidValues.bundle(json).getBinder("cb"));
  }

  @Test
  public void anIntentKeepsItsClipAndSelector() throws Exception {
    Intent intent = new Intent(Intent.ACTION_SEND).setType("image/png");
    intent.setClipData(ClipData.newRawUri("shot", Uri.parse("content://shots/1")));
    intent.setSelector(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY));
    JSONObject json = new JSONObject(AndroidValues.intent(intent).toString());
    assertEquals(
        "content://shots/1",
        json.getJSONObject("clipData").getJSONArray("items").getJSONObject(0).getString("uri"));
    Intent back = AndroidValues.intent(json);
    assertEquals(Uri.parse("content://shots/1"), back.getClipData().getItemAt(0).getUri());
    assertEquals("shot", back.getClipData().getDescription().getLabel().toString());
    assertTrue(back.getSelector().hasCategory(Intent.CATEGORY_APP_GALLERY));
  }

  @Test
  public void aClipKeepsEachItem() throws Exception {
    ClipData clip = ClipData.newHtmlText("note", "hi", "<b>hi</b>");
    clip.addItem(new ClipData.Item(new Intent("com.example.OPEN")));
    JSONObject body = new JSONObject().put("clip", AndroidValues.clipOrNull(clip));
    ClipData back = AndroidValues.clip(new JSONObject(body.toString()), "clip");
    assertEquals("note", back.getDescription().getLabel().toString());
    assertEquals(ClipDescription.MIMETYPE_TEXT_HTML, back.getDescription().getMimeType(0));
    assertEquals("hi", back.getItemAt(0).getText().toString());
    assertEquals("<b>hi</b>", back.getItemAt(0).getHtmlText());
    assertEquals("com.example.OPEN", back.getItemAt(1).getIntent().getAction());
    assertNull(AndroidValues.clip(new JSONObject("{\"clip\":null}"), "clip"));
  }

  @Test
  public void nonFiniteNumbersCross() throws Exception {
    Intent intent =
        new Intent("go")
            .putExtra("nan", Float.NaN)
            .putExtra("inf", Double.POSITIVE_INFINITY)
            .putExtra("floats", new float[] {Float.NEGATIVE_INFINITY, 1f})
            .putExtra("doubles", new double[] {Double.NaN});
    JSONObject json = new JSONObject(AndroidValues.intent(intent).toString());
    assertEquals("[\"f\",\"NaN\"]", json.getJSONObject("extras").getJSONArray("nan").toString());
    Bundle back = AndroidValues.intent(json).getExtras();
    assertTrue(Float.isNaN(back.getFloat("nan")));
    assertEquals(Double.POSITIVE_INFINITY, back.getDouble("inf"), 0);
    assertArrayEquals(
        new float[] {Float.NEGATIVE_INFINITY, 1f}, back.getFloatArray("floats"), 0f);
    assertTrue(Double.isNaN(back.getDoubleArray("doubles")[0]));
    ContentValues values = new ContentValues();
    values.put("score", Double.NaN);
    JSONObject body =
        new JSONObject(new JSONObject().put("v", AndroidValues.contentValues(values)).toString());
    assertTrue(Double.isNaN(AndroidValues.contentValues(body, "v").getAsDouble("score")));
  }

  @Test
  @SuppressWarnings("deprecation") // the untyped getters: what an app on an older SDK calls
  public void parcelableArraysListsAndSparseArraysCross() throws Exception {
    android.util.SparseArray<android.os.Parcelable> sparse = new android.util.SparseArray<>();
    sparse.put(3, Uri.parse("content://a/3"));
    sparse.put(9, new Intent("nine"));
    Bundle extras = new Bundle();
    extras.putSparseParcelableArray("sparse", sparse);
    extras.putParcelableArray("array", new Uri[] {Uri.parse("content://a/1"), null});
    extras.putParcelableArrayList(
        "list", new ArrayList<>(List.of(new Intent("one"), Uri.parse("content://a/2"))));
    Intent intent = new Intent("go").putExtras(extras);
    JSONObject json = new JSONObject(AndroidValues.intent(intent).toString());
    assertEquals("sparse", json.getJSONObject("extras").getJSONArray("sparse").getString(0));
    Bundle back = AndroidValues.intent(json).getExtras();
    android.util.SparseArray<android.os.Parcelable> sparseBack =
        back.getSparseParcelableArray("sparse");
    assertEquals(2, sparseBack.size());
    assertEquals(Uri.parse("content://a/3"), sparseBack.get(3));
    assertEquals("nine", ((Intent) sparseBack.get(9)).getAction());
    android.os.Parcelable[] array = back.getParcelableArray("array");
    assertEquals(Uri.parse("content://a/1"), array[0]);
    assertNull(array[1]);
    ArrayList<android.os.Parcelable> list = back.getParcelableArrayList("list");
    assertEquals("one", ((Intent) list.get(0)).getAction());
    assertEquals(Uri.parse("content://a/2"), list.get(1));
  }

  @Test
  public void sizesAndCharSequenceArraysCross() throws Exception {
    Bundle extras = new Bundle();
    extras.putSize("size", new android.util.Size(640, 480));
    extras.putSizeF("sizeF", new android.util.SizeF(1.5f, 2.25f));
    extras.putCharSequenceArray(
        "texts", new CharSequence[] {new android.text.SpannableString("a"), null});
    extras.putCharSequenceArrayList(
        "list", new ArrayList<>(List.of(new android.text.SpannableString("b"))));
    JSONObject json = new JSONObject(AndroidValues.intent(new Intent("go").putExtras(extras)).toString());
    Bundle back = AndroidValues.intent(json).getExtras();
    assertEquals(new android.util.Size(640, 480), back.getSize("size"));
    assertEquals(1.5f, back.getSizeF("sizeF").getWidth(), 0f);
    assertEquals(2.25f, back.getSizeF("sizeF").getHeight(), 0f);
    assertEquals("a", back.getCharSequenceArray("texts")[0].toString());
    assertNull(back.getCharSequenceArray("texts")[1]);
    assertEquals("b", back.getCharSequenceArrayList("list").get(0).toString());
  }

  @Test
  public void anUnknownParcelableIsLeftOutAndTheRestArrives() throws Exception {
    JSONObject json =
        new JSONObject(
            "{\"action\":\"go\",\"extras\":{\"n\":[\"i\",3],"
                + "\"theirs\":[\"parcelable\",{\"class\":\"com.example.Nope\",\"items\":[]}]}}");
    Intent intent = AndroidValues.intent(json);
    assertEquals("go", intent.getAction());
    assertEquals(3, intent.getIntExtra("n", 0));
    assertTrue(!intent.getExtras().containsKey("theirs"));
  }

  @Test
  public void anIntentKeepsItsSourceBounds() throws Exception {
    Intent intent = new Intent("go");
    intent.setSourceBounds(new android.graphics.Rect(1, 2, 30, 40));
    JSONObject json = new JSONObject(AndroidValues.intent(intent).toString());
    assertEquals("[1,2,30,40]", json.getJSONArray("sourceBounds").toString());
    assertEquals(
        new android.graphics.Rect(1, 2, 30, 40), AndroidValues.intent(json).getSourceBounds());
  }

  @Test
  public void aClipKeepsItsDescriptionsExtras() throws Exception {
    ClipData clip = ClipData.newPlainText("otp", "123456");
    android.os.PersistableBundle nested = new android.os.PersistableBundle();
    nested.putLong("at", 7L);
    android.os.PersistableBundle extras = new android.os.PersistableBundle();
    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
    extras.putPersistableBundle("meta", nested);
    clip.getDescription().setExtras(extras);
    JSONObject json = new JSONObject(AndroidValues.clip(clip).toString());
    android.os.PersistableBundle back = AndroidValues.clip(json).getDescription().getExtras();
    assertTrue(back.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE));
    assertEquals(7L, back.getPersistableBundle("meta").getLong("at"));
  }

  @Test
  public void contentValuesKeepTheirTypes() throws Exception {
    ContentValues values = new ContentValues();
    values.put("title", "Inbox");
    values.put("count", 3);
    values.put("size", 1L << 33);
    values.put("small", (short) 4);
    values.put("read", false);
    values.put("score", 0.5);
    values.put("blob", new byte[] {7});
    values.putNull("gone");
    JSONObject body = new JSONObject().put("values", AndroidValues.contentValues(values));
    ContentValues back = AndroidValues.contentValues(new JSONObject(body.toString()), "values");
    assertArrayEquals(new byte[] {7}, back.getAsByteArray("blob"));
    values.remove("blob");
    back.remove("blob");
    assertEquals(values, back);
    assertEquals(Short.class, back.get("small").getClass());
  }

  @Test(expected = IllegalArgumentException.class)
  public void anUntaggedExtraIsRefused() throws Exception {
    AndroidValues.intent(new JSONObject("{\"extras\":{\"n\":1}}"));
  }
}
