package ee.schimke.composeai.simulator.apksim.play.gms;

import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Play services' SafeParcelable format, written and read without its classes: an object is a header and numbered
 * fields, each with its size. The numbers are in the client library's {@code @SafeParcelable.Field} annotations.
 */
public final class SafeParcels {
  private static final int SAFE_PARCEL_MAGIC = 0x4f45;

  private SafeParcels() {}

  public static int beginSafeParcel(Parcel p) {
    p.writeInt(0xFFFF0000 | SAFE_PARCEL_MAGIC);
    int pos = p.dataPosition();
    p.writeInt(0);
    return pos;
  }

  public static void finishSafeParcel(Parcel p, int pos) {
    int end = p.dataPosition();
    p.setDataPosition(pos);
    p.writeInt(end - pos - 4);
    p.setDataPosition(end);
  }

  public static int beginField(Parcel p, int fieldId) {
    p.writeInt(0xFFFF0000 | (fieldId & 0xFFFF));
    int pos = p.dataPosition();
    p.writeInt(0);
    return pos;
  }

  public static void finishField(Parcel p, int pos) {
    int end = p.dataPosition();
    p.setDataPosition(pos);
    p.writeInt(end - pos - 4);
    p.setDataPosition(end);
  }

  public static void writeIntField(Parcel p, int fieldId, int val) {
    p.writeInt((4 << 16) | (fieldId & 0xFFFF));
    p.writeInt(val);
  }

  public static void writeLongField(Parcel p, int fieldId, long val) {
    p.writeInt((8 << 16) | (fieldId & 0xFFFF));
    p.writeLong(val);
  }

  public static void writeBoolField(Parcel p, int fieldId, boolean val) {
    p.writeInt((4 << 16) | (fieldId & 0xFFFF));
    p.writeInt(val ? 1 : 0);
  }

  public static void writeDoubleField(Parcel p, int fieldId, double val) {
    p.writeInt((8 << 16) | (fieldId & 0xFFFF));
    p.writeDouble(val);
  }

  public static void writeStringField(Parcel p, int fieldId, String val) {
    if (val == null) return;
    int pos = beginField(p, fieldId);
    p.writeString(val);
    finishField(p, pos);
  }

  public static void writeByteArrayField(Parcel p, int fieldId, byte[] val) {
    if (val == null) return;
    int pos = beginField(p, fieldId);
    p.writeByteArray(val);
    finishField(p, pos);
  }

  public static void writeParcelableField(Parcel p, int fieldId, Consumer<Parcel> writer) {
    int pos = beginField(p, fieldId);
    writer.accept(p);
    finishField(p, pos);
  }

  public static <T> void writeListField(Parcel p, int fieldId, List<T> items, java.util.function.BiConsumer<Parcel, T> writer) {
    int pos = beginField(p, fieldId);
    p.writeInt(items.size());
    for (T item : items) {
      int sizePos = p.dataPosition();
      p.writeInt(0);
      int start = p.dataPosition();
      writer.accept(p, item);
      int end = p.dataPosition();
      p.setDataPosition(sizePos);
      p.writeInt(end - start);
      p.setDataPosition(end);
    }
    finishField(p, pos);
  }

  /** The bytes of an object, as a client reads it from an extra. */
  public static byte[] bytes(Consumer<Parcel> writer) {
    Parcel p = Parcel.obtain();
    try {
      writer.accept(p);
      return p.marshall();
    } finally {
      p.recycle();
    }
  }

  /** The fields of an object in {@code bytes}. */
  public static Fields read(byte[] bytes) {
    Parcel p = Parcel.obtain();  // (not recycled: the fields are read from it later)
    p.unmarshall(bytes, 0, bytes.length);
    p.setDataPosition(0);
    return read(p);
  }

  /** An object of a Parcelable class in the app, whose name its library keeps, for an extra the app reads as one. */
  public static Parcelable clientObject(android.app.Application app, String name, Consumer<Parcel> writer) {
    Parcel p = Parcel.obtain();
    try {
      writer.accept(p);
      p.setDataPosition(0);
      Object creator = app.getClassLoader().loadClass(name).getField("CREATOR").get(null);
      return (Parcelable) ((Parcelable.Creator<?>) creator).createFromParcel(p);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("the app has no " + name, e);
    } finally {
      p.recycle();
    }
  }

  /**
   * The fields of one object in a Parcel; the readers answer null (or the default) for a field left out. They leave the
   * Parcel where it was, so that a call's further arguments can be read before, between or after them.
   */
  public static final class Fields {
    private final Parcel parcel;
    private final Map<Integer, Integer> positions = new HashMap<>();
    private final Map<Integer, Integer> sizes = new HashMap<>();
    private final int start;
    private int end;

    private Fields(Parcel parcel, int start) {
      this.parcel = parcel;
      this.start = start;
    }

    /** The object's own bytes. */
    public byte[] marshall() {
      Parcel copy = Parcel.obtain();
      try {
        copy.appendFrom(parcel, start, end - start);
        return copy.marshall();
      } finally {
        copy.recycle();
      }
    }

    private <T> T at(int field, T absent, Supplier<T> reader) {
      Integer pos = positions.get(field);
      if (pos == null || sizes.get(field) == 0) return absent;
      int before = parcel.dataPosition();
      parcel.setDataPosition(pos);
      try {
        return reader.get();
      } finally {
        parcel.setDataPosition(before);
      }
    }

    public int integer(int field, int absent) {
      return at(field, absent, parcel::readInt);
    }

    public long longer(int field, long absent) {
      return at(field, absent, parcel::readLong);
    }

    public float floating(int field, float absent) {
      return at(field, absent, parcel::readFloat);
    }

    public double doubled(int field, double absent) {
      return at(field, absent, parcel::readDouble);
    }

    public String string(int field) {
      return at(field, null, parcel::readString);
    }

    /** Null when left out. */
    public List<String> strings(int field) {
      return at(field, null, parcel::createStringArrayList);
    }

    /** Null when left out. */
    public String[] stringArray(int field) {
      return at(field, null, parcel::createStringArray);
    }

    public byte[] bytes(int field) {
      return at(field, null, parcel::createByteArray);
    }

    public IBinder binder(int field) {
      return at(field, null, parcel::readStrongBinder);
    }

    public android.os.Bundle bundle(int field, ClassLoader loader) {
      return at(field, null, () -> parcel.readBundle(loader));
    }

    public <T> T parcelable(int field, Parcelable.Creator<T> creator) {
      return at(field, null, () -> creator.createFromParcel(parcel));
    }

    /** The fields of an object in a field of this one. */
    public Fields object(int field) {
      return at(field, null, () -> read(parcel));
    }

    public <T> List<T> list(int field, Parcelable.Creator<T> creator) {
      return items(field, () -> creator.createFromParcel(parcel));
    }

    /** The fields of each object in a list. */
    public List<Fields> objects(int field) {
      return items(field, () -> read(parcel));
    }

    /** A list of any values, each with its kind. */
    public List<?> objectList(int field, ClassLoader loader) {
      return at(field, null, () -> parcel.readArrayList(loader));
    }

    private <T> List<T> items(int field, Supplier<T> reader) {
      return at(field, new ArrayList<>(), () -> {
        List<T> out = new ArrayList<>();
        int count = parcel.readInt();
        for (int i = 0; i < count; i++) {
          if (parcel.readInt() != 0) out.add(reader.get());
        }
        return out;
      });
    }
  }

  /** Reads an AIDL argument: null for a null one. The Parcel is left after it. */
  public static Fields readArgument(Parcel p) {
    return p.dataAvail() < 4 || p.readInt() == 0 ? null : read(p);
  }

  public static Fields read(Parcel p) {
    int start = p.dataPosition();
    int header = p.readInt();
    if ((header & 0xFFFF) != SAFE_PARCEL_MAGIC) return null;
    int size = (header >>> 16) == 0xFFFF ? p.readInt() : (header >>> 16);
    int end = p.dataPosition() + size;
    Fields f = new Fields(p, start);
    f.end = end;
    while (p.dataPosition() < end) {
      int fieldHeader = p.readInt();
      int fieldSize = (fieldHeader >>> 16) == 0xFFFF ? p.readInt() : (fieldHeader >>> 16);
      f.positions.put(fieldHeader & 0xFFFF, p.dataPosition());
      f.sizes.put(fieldHeader & 0xFFFF, fieldSize);
      p.setDataPosition(p.dataPosition() + fieldSize);
    }
    return f;
  }
}
