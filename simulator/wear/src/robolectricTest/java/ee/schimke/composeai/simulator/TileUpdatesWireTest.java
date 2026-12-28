package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/** {@link TileUpdates}' services as androidx looks them up, and their AIDL's wire. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
public class TileUpdatesWireTest {

  @Test
  public void androidxFindsBothRequestersByAction() {
    Application app = RuntimeEnvironment.getApplication();
    TileUpdates.install(app);
    for (String action : List.of(TileUpdates.PULL_ACTION, TileUpdates.PUSH_ACTION)) {
      Intent query = new Intent(action).setPackage(TileUpdates.SYSUI_PACKAGE);
      List<ResolveInfo> found = app.getPackageManager().queryIntentServices(query, 0);
      assertEquals(action, 1, found.size());
      // The intent it then binds names the class too.
      Intent bind = query.setClassName(TileUpdates.SYSUI_PACKAGE, found.get(0).serviceInfo.name);
      assertEquals(
          new Intent(action).setComponent(bind.getComponent()).toUri(0),
          TileUpdates.canonicalBindIntent(bind).toUri(0));
    }
    Intent other = new Intent("other").setPackage(TileUpdates.SYSUI_PACKAGE);
    assertTrue(other == TileUpdates.canonicalBindIntent(other));
  }

  @Test
  public void readsTheInstanceOutOfTheProto() {
    assertEquals(3, TileUpdates.tileId(new byte[] {0x08, 3}));
    assertEquals(300, TileUpdates.tileId(new byte[] {0x08, (byte) 0xac, 0x02}));
    // WearWidgetUpdateRequestProto has a namespace after the id.
    assertEquals(3, TileUpdates.tileId(new byte[] {0x08, 3, 0x12, 1, 't'}));
    assertEquals(TileUpdates.EVERY_INSTANCE, TileUpdates.tileId(new byte[0]));
    assertEquals(TileUpdates.EVERY_INSTANCE, TileUpdates.tileId(null));
  }

  @Test
  public void pullTakesAComponentWithoutAnInstance() throws Exception {
    Parcel data = Parcel.obtain();
    data.writeInterfaceToken("androidx.wear.tiles.TileUpdateRequesterService");
    data.writeInt(1);
    new ComponentName("app", "app.Tile").writeToParcel(data, 0);
    data.writeInt(0);
    assertTrue(new TileUpdates.PullBinder(() -> null).transact(2, data, null, IBinder.FLAG_ONEWAY));
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    data.recycle();
  }

  @Test
  public void pushForAWidgetThatIsNotThereAnswersWithAnError() throws Exception {
    pushToNoWidget(null);
  }

  @Test
  public void pushReadsPastThePendingIntentsOfADocument() throws Exception {
    Bundle extras = new Bundle();
    extras.putBundle("pending_intents", new Bundle());
    pushToNoWidget(extras);
  }

  private static void pushToNoWidget(Bundle extras) throws Exception {
    List<Integer> answers = new ArrayList<>();
    Binder callback =
        new Binder() {
          @Override
          protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            data.enforceInterface("androidx.glance.wear.parcel.IExecutionCallback");
            answers.add(code);
            if (code == 2) answers.add(data.readInt());
            return true;
          }
        };
    Parcel data = Parcel.obtain();
    data.writeInterfaceToken("androidx.glance.wear.parcel.IWearWidgetUpdateRequester");
    parcelable(data, new byte[] {0x08, 3}, false, null);
    parcelable(data, new byte[] {1, 2, 3}, true, extras);
    data.writeStrongBinder(callback);
    assertTrue(new TileUpdates.PushBinder((id, content, sent) -> false).transact(2, data, null, IBinder.FLAG_ONEWAY));
    // The app's binder thread is not held up by the main thread.
    assertTrue(answers.isEmpty());
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    assertEquals(List.of(2, 2), answers);
    data.recycle();
  }

  /** As the AIDL compiler writes a parcelable: present, its size, the payload, its other fields. */
  private static void parcelable(Parcel data, byte[] payload, boolean content, Bundle extras) {
    data.writeInt(1);
    int start = data.dataPosition();
    data.writeInt(0);
    data.writeByteArray(payload);
    if (content) data.writeTypedObject(extras, 0);
    int end = data.dataPosition();
    data.setDataPosition(start);
    data.writeInt(end - start);
    data.setDataPosition(end);
  }
}
