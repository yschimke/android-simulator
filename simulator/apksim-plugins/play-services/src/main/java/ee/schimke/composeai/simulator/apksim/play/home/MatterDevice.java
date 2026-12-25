package ee.schimke.composeai.simulator.apksim.play.home;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;

import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.Arrays;
import java.util.Locale;

/** A made-up Matter device: a test vendor's light unless something says otherwise. {@code room} and {@code token} may be null. */
record MatterDevice(String name, int vendor, int product, int type, String room, String token) {
  private static final int TEST_VENDOR = 0xFFF1;
  private static final int TEST_PRODUCT = 0x8000;
  private static final int LIGHT = 0x0100;

  /** From the command's words, null when they are not one. */
  static MatterDevice of(String[] a, int from) {
    int vendor = TEST_VENDOR;
    int product = TEST_PRODUCT;
    int type = LIGHT;
    String room = null;
    int i = from;
    try {
      for (; i < a.length; i++) {
        if (a[i].startsWith("vendor=")) vendor = id(a[i]);
        else if (a[i].startsWith("product=")) product = id(a[i]);
        else if (a[i].startsWith("type=")) type = id(a[i]);
        else if (a[i].startsWith("room=")) room = a[i].substring("room=".length()).replace('_', ' ');
        else break;
      }
    } catch (NumberFormatException e) {
      return null;
    }
    String name = String.join(" ", Arrays.asList(a).subList(i, a.length)).strip();
    return name.isEmpty() ? null : new MatterDevice(name, vendor, product, type, room, null);
  }

  private static int id(String option) {
    int id = Integer.decode(option.substring(option.indexOf('=') + 1));
    if (id < 0 || id > 0xFFFF) throw new NumberFormatException();
    return id;
  }

  /** The one a request is about: what its code and its DeviceInfo say of it, with the name the app gives it. */
  static MatterDevice asked(String nameHint, MatterCode code, SafeParcels.Fields info) {
    int vendor = info != null && info.integer(1, 0) != 0 ? info.integer(1, 0) : code != null && code.vendor() != 0 ? code.vendor() : TEST_VENDOR;
    int product = info != null && info.integer(2, 0) != 0 ? info.integer(2, 0) : code != null && code.product() != 0 ? code.product() : TEST_PRODUCT;
    return new MatterDevice(nameHint == null || nameHint.isBlank() ? "Matter device" : nameHint, vendor, product, LIGHT, null, null);
  }

  /** As the app's own service has added it: with its token, and its names where it has any. */
  MatterDevice as(String name, String room, String token) {
    return new MatterDevice(name == null || name.isBlank() ? this.name : name, vendor, product, type, room == null ? this.room : room, token);
  }

  /** A DeviceDescriptor. */
  void write(Parcel p) {
    int o = beginSafeParcel(p);
    writeIntField(p, 1, vendor);
    writeIntField(p, 2, product);
    writeIntField(p, 3, type);
    finishSafeParcel(p, o);
  }

  @Override
  public String toString() {
    return String.format(Locale.ROOT, "\"%s\" vendor=0x%04X product=0x%04X type=0x%04X", name, vendor, product, type)
        + (room == null ? "" : " room=\"" + room + "\"") + (token == null ? "" : " token=\"" + token + "\"");
  }
}
