package ee.schimke.composeai.simulator.apksim.play.home;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeBoolField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeByteArrayField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeLongField;

import android.os.Parcel;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** The credentials of Thread networks that Play services keeps, each by the border router it came with. */
final class ThreadNetworks {
  private static final String USAGE = "usage: thread | thread add [id=HEX] [own] DATASET | thread new [id=HEX] [own] NAME | thread prefer ID|none"
      + " | thread remove ID | thread screen ask|ok|cancel | thread fail ok|CODE | thread clear"
      + " (DATASET is an active operational dataset in hex; own is as if the app had added it)";
  // The kinds of a dataset's parts.
  private static final int EXTENDED_PAN_ID = 2;
  private static final int NAME = 3;
  private static final int NETWORK_KEY = 5;
  /** What an active dataset has, without which the client throws. */
  private static final List<Integer> PARTS = List.of(0, 1, EXTENDED_PAN_ID, NAME, 4, NETWORK_KEY, 7, 12, 14, 53);
  /** The most a dataset has. */
  private static final int LONGEST = 254;

  /** One router's; {@code own} when the app added it, which alone may then read it without asking. */
  record Credentials(String id, byte[] dataset, long created, long updated, boolean own) {
    byte[] part(int kind) {
      return ThreadNetworks.part(dataset, kind);
    }

    String name() {
      byte[] name = part(NAME);
      return name == null ? "" : new String(name, StandardCharsets.UTF_8);
    }

    byte[] extendedPanId() {
      return part(EXTENDED_PAN_ID);
    }

    /** Whether it is the same network, whatever else its dataset has. */
    boolean same(byte[] other) {
      return Arrays.equals(part(EXTENDED_PAN_ID), ThreadNetworks.part(other, EXTENDED_PAN_ID))
          && Arrays.equals(part(NETWORK_KEY), ThreadNetworks.part(other, NETWORK_KEY));
    }

    /** A ThreadNetworkCredentials. */
    void write(Parcel p) {
      int o = beginSafeParcel(p);
      writeByteArrayField(p, 1, dataset);
      writeLongField(p, 2, created);
      writeLongField(p, 3, updated);
      writeBoolField(p, 4, this == preferred());
      finishSafeParcel(p, o);
    }

    @Override
    public String toString() {
      return id + " \"" + name() + "\"" + (own ? " own" : "") + " " + HexFormat.of().formatHex(dataset);
    }
  }

  private static final List<Credentials> all = new ArrayList<>();
  private static Credentials preferred;  // stays when its router's are removed
  private static Home.How screen;
  private static int failure;
  private static int made;

  private ThreadNetworks() {}

  static synchronized void clear() {
    all.clear();
    preferred = null;
    screen = Home.How.usual();
    failure = 0;
    made = 0;
  }

  static synchronized List<Credentials> all() {
    return List.copyOf(all);
  }

  static synchronized Credentials preferred() {
    return preferred;
  }

  static synchronized Home.How screen() {
    return screen;
  }

  /** The code with which every call fails, 0 for none. */
  static synchronized int failure() {
    return failure;
  }

  /** Adds or replaces a router's; the first there are become the preferred ones. False for no dataset. */
  static synchronized boolean put(byte[] id, byte[] dataset, boolean own) {
    if (dataset.length > LONGEST || !PARTS.stream().allMatch(kind -> part(dataset, kind) != null)) return false;
    String hex = HexFormat.of().formatHex(id);
    long now = System.currentTimeMillis();
    long created = now;
    for (Credentials c : all) {
      if (c.id.equals(hex)) created = c.created;
    }
    Credentials c = new Credentials(hex, dataset, created, now, own);
    boolean was = preferred != null && preferred.id.equals(hex) && preferred.same(dataset);
    all.removeIf(o -> o.id.equals(hex));
    all.add(c);
    if (preferred == null || was) preferred = c;
    return true;
  }

  /** Removes what the app added for a router. False when it added nothing. */
  static synchronized boolean remove(byte[] id) {
    String hex = HexFormat.of().formatHex(id);
    return all.removeIf(c -> c.own && c.id.equals(hex));
  }

  /** A part of a dataset: each is its kind, its length and so many bytes. Null when it is not there, or the dataset is none. */
  private static byte[] part(byte[] dataset, int kind) {
    byte[] found = null;
    int i = 0;
    while (i < dataset.length) {
      if (i + 2 > dataset.length || i + 2 + (dataset[i + 1] & 0xFF) > dataset.length) return null;
      int end = i + 2 + (dataset[i + 1] & 0xFF);
      if ((dataset[i] & 0xFF) == kind) found = Arrays.copyOfRange(dataset, i + 2, end);
      i = end;
    }
    return found;
  }

  /** A dataset with everything one has, on channel 15: the same for the same name. */
  private static byte[] dataset(String name) {
    byte[] random;
    try {
      random = MessageDigest.getInstance("SHA-512").digest(name.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
    HexFormat hex = HexFormat.of();
    byte[] called = name.getBytes(StandardCharsets.UTF_8);
    return hex.parseHex("0e080000000000010000" + "000300000f" + "35060004001fffe0"
        + "0208" + hex.formatHex(random, 0, 8)
        + "0708fd" + hex.formatHex(random, 8, 15)
        + "0510" + hex.formatHex(random, 16, 32)
        + "03" + hex.toHexDigits((byte) called.length) + hex.formatHex(called)
        + "01021" + hex.formatHex(random, 32, 34).substring(1)
        + "0410" + hex.formatHex(random, 34, 50)
        + "0c0402a0f7f8");
  }

  static synchronized String command(String[] a) {
    if (a.length == 1) {
      return "screen=" + screen + (failure == 0 ? "" : " fail=" + failure) + " preferred=" + (preferred == null ? "none" : preferred.id) + " credentials=" + all;
    }
    if (a.length == 2 && !a[1].equals("clear")) return USAGE;
    switch (a[1]) {
      case "add", "new" -> {
        return add(a);
      }
      case "prefer" -> {
        Credentials c = a.length == 3 ? of(a[2]) : null;
        if (c == null && !(a.length == 3 && a[2].equals("none"))) return a.length == 3 ? "error: no credentials of " + a[2] : USAGE;
        preferred = c;
      }
      case "remove" -> {
        if (a.length != 3) return USAGE;
        if (!all.remove(of(a[2]))) return "error: no credentials of " + a[2];
      }
      case "screen" -> {
        Home.How how = Home.How.of(a, 2);
        if (how == null || how.error() != 0) return USAGE;
        screen = how;
      }
      case "fail" -> {
        if (a.length != 3 || !a[2].matches("ok|[1-9][0-9]{0,4}")) return USAGE;
        failure = a[2].equals("ok") ? 0 : Integer.parseInt(a[2]);
      }
      case "clear" -> {
        if (a.length != 2) return USAGE;
        clear();
      }
      default -> {
        return USAGE;
      }
    }
    return "ok";
  }

  private static String add(String[] a) {
    String id = null;
    boolean own = false;
    int i = 2;
    for (; i < a.length; i++) {
      if (id == null && a[i].matches("id=([0-9a-fA-F]{2}){1,16}")) id = a[i].substring(3).toLowerCase(Locale.ROOT);
      else if (!own && a[i].equals("own")) own = true;
      else break;
    }
    String what = String.join(" ", Arrays.asList(a).subList(i, a.length));
    byte[] dataset;
    if (a[1].equals("new")) {
      if (what.isEmpty() || what.getBytes(StandardCharsets.UTF_8).length > 16) return "error: a network's name has 1 to 16 bytes";
      dataset = dataset(what);
    } else {
      if (!what.matches("([0-9a-fA-F]{2})+")) return USAGE;
      dataset = HexFormat.of().parseHex(what);
    }
    if (id == null) id = String.format(Locale.ROOT, "%032x", ++made);
    if (!put(HexFormat.of().parseHex(id), dataset, own)) return "error: no active dataset: it has the parts " + PARTS;
    return "ok " + id;
  }

  private static Credentials of(String id) {
    for (Credentials c : all) {
      if (c.id.equalsIgnoreCase(id)) return c;
    }
    return null;
  }
}
