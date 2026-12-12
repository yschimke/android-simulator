package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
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
            .putExtra("parcel", new ComponentName("com.example", "com.example.X"));
    JSONObject json = AndroidValues.intent(intent);
    JSONObject extras = json.getJSONObject("extras");
    assertEquals("[\"i\",7]", extras.getJSONArray("i").toString());
    assertEquals("[\"l\",1099511627776]", extras.getJSONArray("l").toString());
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
        back.getParcelable("parcel", ComponentName.class));
  }

  @Test(expected = IllegalArgumentException.class)
  public void anUntaggedExtraIsRefused() throws Exception {
    AndroidValues.intent(new JSONObject("{\"extras\":{\"n\":1}}"));
  }
}
