package ee.schimke.composeai.simulator.shadows;

import android.os.ParcelFileDescriptor;
import android.os.Parcel;
import android.os.Parcelable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowParcelFileDescriptor;
import org.robolectric.util.ReflectionHelpers;

/**
 * Robolectric's {@code ParcelFileDescriptor} shadow, which can cross between the device's apps and
 * processes: Robolectric backs each one with a host file (a pipe's too) and parcels an id into its
 * JVM's table, which another app's simulator cannot read. With a device bus it is parcelled as the
 * file's path, mode and position, and the receiving app opens the same file there, as a descriptor
 * passed over the binder is the same open file in the other process: what one side writes, the
 * other reads. Added to the shadow map by name, by {@code SimulatorSandbox}.
 */
@Implements(ParcelFileDescriptor.class)
public class SimulatorShadowParcelFileDescriptor extends ShadowParcelFileDescriptor {

  /** Written before a path in place of Robolectric's id: "PfDp". */
  static final int MAGIC = 0x50664470;

  private static final String BUS_PROPERTY = "composeai.simulator.device.bus";

  static final Parcelable.Creator<ParcelFileDescriptor> CREATOR =
      new Parcelable.Creator<ParcelFileDescriptor>() {
        @Override
        public ParcelFileDescriptor createFromParcel(Parcel in) {
          int start = in.dataPosition();
          if (in.readInt() == MAGIC) {
            String path = in.readString();
            int mode = in.readInt();
            long position = in.readLong();
            try {
              // The same file, not truncated or created again: it is already open on the other side.
              ParcelFileDescriptor pfd =
                  ParcelFileDescriptor.open(
                      new File(path),
                      mode
                          & ~(ParcelFileDescriptor.MODE_TRUNCATE
                              | ParcelFileDescriptor.MODE_CREATE));
              RandomAccessFile file =
                  ReflectionHelpers.callInstanceMethod(Shadow.extract(pfd), "getFile");
              if ((mode & ParcelFileDescriptor.MODE_APPEND) == 0) file.seek(position);
              return pfd;
            } catch (IOException e) {
              throw new IllegalStateException("cannot open the descriptor's file " + path, e);
            }
          }
          in.setDataPosition(start);
          Parcelable.Creator<ParcelFileDescriptor> robolectric =
              ReflectionHelpers.getStaticField(ShadowParcelFileDescriptor.class, "CREATOR");
          return robolectric.createFromParcel(in);
        }

        @Override
        public ParcelFileDescriptor[] newArray(int size) {
          return new ParcelFileDescriptor[size];
        }
      };

  @Implementation
  protected static void __staticInitializer__() {
    Shadow.directInitialize(ParcelFileDescriptor.class);
    ReflectionHelpers.setStaticField(ParcelFileDescriptor.class, "CREATOR", CREATOR);
  }

  @Implementation
  @Override
  protected void writeToParcel(Parcel out, int flags) {
    File file = ReflectionHelpers.getField(this, "origFile");
    if (System.getProperty(BUS_PROPERTY) == null || file == null) {
      super.writeToParcel(out, flags);
      return;
    }
    int mode = ReflectionHelpers.getField(this, "origMode");
    long position;
    try {
      RandomAccessFile open = ReflectionHelpers.callInstanceMethod(this, "getFile");
      position = open.getFilePointer();
    } catch (IOException | RuntimeException e) {
      position = 0;
    }
    out.writeInt(MAGIC);
    out.writeString(file.getAbsolutePath());
    out.writeInt(mode);
    out.writeLong(position);
    if ((flags & Parcelable.PARCELABLE_WRITE_RETURN_VALUE) != 0) {
      try {
        close();
      } catch (IOException e) {
        // Closing what was handed over: nothing left to do with it here.
      }
    }
  }
}
