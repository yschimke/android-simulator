package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import android.content.Intent;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.os.Messenger;
import android.os.Parcel;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/**
 * {@link BinderParcels}: a parcel with binders in it marshalls, which Robolectric's alone refuses,
 * and its binders come back as the objects they were in the app that sent them.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class BinderParcelsTest {

  @Test
  public void aBinderRoundTripsToItself() {
    Binder binder = new Binder();
    Parcel parcel = Parcel.obtain();
    parcel.writeInt(7);
    parcel.writeStrongBinder(binder);
    parcel.writeString("after");
    byte[] bytes = BinderParcels.marshall(parcel);

    // The parcel marshalled is as it was.
    parcel.setDataPosition(0);
    assertEquals(7, parcel.readInt());
    assertSame(binder, parcel.readStrongBinder());
    assertEquals("after", parcel.readString());
    parcel.recycle();

    Parcel back = Parcel.obtain();
    BinderParcels.unmarshall(back, bytes);
    assertEquals(7, back.readInt());
    assertSame(binder, back.readStrongBinder());
    assertEquals("after", back.readString());
    back.recycle();
  }

  @Test
  public void aMessengerInAnIntentCrosses() throws Exception {
    Messenger messenger = new Messenger(new Handler(Looper.getMainLooper()));
    Intent intent = new Intent("go").putExtra("replyTo", messenger).putExtra("n", 3);
    JSONObject json = new JSONObject(AndroidValues.intent(intent).toString());
    assertEquals(
        "parcelable", json.getJSONObject("extras").getJSONArray("replyTo").getString(0));
    Intent back = AndroidValues.intent(json);
    assertEquals(3, back.getIntExtra("n", 0));
    Messenger received = back.getParcelableExtra("replyTo", Messenger.class);
    assertSame(messenger.getBinder(), received.getBinder());
  }
}
