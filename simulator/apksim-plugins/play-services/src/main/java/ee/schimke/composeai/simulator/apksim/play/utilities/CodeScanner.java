package ee.schimke.composeai.simulator.apksim.play.utilities;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeBoolField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeByteArrayField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeParcelableField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.widget.EditText;
import dev.apksim.plugin.ActivityResultHandler;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The code scanner: a screen of Google's, here a dialog in which the code's text is typed, or the {@code scan} command.
 * And which optional modules Play services has: only the scanner's.
 */
final class CodeScanner {
  static final String SCAN = "com.google.android.gms.mlkit.ACTION_SCAN_BARCODE";
  private static final int ERROR_CANCELED = 201;
  private static final List<String> FORMATS = List.of("code128", "code39", "code93", "codabar", "datamatrix", "ean13", "ean8",
      "itf", "qr", "upca", "upce", "pdf417", "aztec");  // each is the next bit
  private static final String USAGE = "usage: scan | scan code [format=" + String.join("|", FORMATS) + "] TEXT | scan cancel";

  private record Code(String text, int format) {}

  private Consumer<Code> open;  // the screen's answer
  private Code next;
  private boolean cancelNext;
  private int requests;
  private int scans;
  private int accepted;

  synchronized boolean start(Activity over, Intent intent, ActivityResultHandler.ResultCallback answer) {
    if (!SCAN.equals(intent.getAction()) || !GmsPackages.GMS.equals(intent.getPackage())) return false;
    if (open == null) scans++;
    else dropped();
    accepted = intent.getIntExtra("extra_supported_formats", 0);
    if (next != null && !takes(next)) {
      System.err.println("[apksim] scan code: not a format the app takes: " + next.text);
      next = null;
    }
    if (cancelNext || next != null) {
      Code code = cancelNext ? null : next;
      next = null;
      cancelNext = false;
      answer(answer, code);
      return true;
    }
    String name = intent.getStringExtra("extra_calling_app_name");
    int request = ++requests;
    Sheet.<Code>show(over, (sheet, done) -> {
      synchronized (this) {
        open = done;
      }
      EditText text = new EditText(over);
      text.setHint("The code's text");
      text.setSingleLine();
      sheet.setTitle("Scan a code for " + name + " (no camera)").setView(text)
          .setPositiveButton("Scan", (d, w) -> done.accept(new Code(text.getText().toString(), first(accepted))))
          .setNegativeButton("Cancel", (d, w) -> done.accept(null));
    }, code -> {
      synchronized (this) {
        if (request != requests) return;
        open = null;
      }
      answer(answer, code);
    });
    return true;
  }

  /** The client's own activity asks again when a rotation makes it again: the first screen goes without an answer. */
  private void dropped() {
    Consumer<Code> before = open;
    open = null;
    requests++;
    before.accept(null);
  }

  private boolean takes(Code code) {
    return accepted == 0 || (accepted & code.format) != 0;
  }

  /** A QR code when the app takes one. */
  private static int first(int accepted) {
    int qr = 1 << FORMATS.indexOf("qr");
    return accepted == 0 || (accepted & qr) != 0 ? qr : Integer.lowestOneBit(accepted);
  }

  private static void answer(ActivityResultHandler.ResultCallback answer, Code code) {
    if (code == null) {
      answer.deliver(Activity.RESULT_CANCELED, new Intent().putExtra("extra_error_code", ERROR_CANCELED));
      return;
    }
    Parcel p = Parcel.obtain();
    try {
      write(p, code);
      answer.deliver(Activity.RESULT_OK, new Intent().putExtra("extra_barcode_result", p.marshall()));
    } finally {
      p.recycle();
    }
  }

  private static final Pattern WIFI = Pattern.compile("([TSP]):((?:\\\\.|[^;\\\\])*)(?:;|$)");

  /** The code as the client reads it, with what its text means, as ML Kit reads the common kinds. */
  private static void write(Parcel p, Code code) {
    String text = code.text;
    String lower = text.toLowerCase(Locale.ROOT);
    int o = beginSafeParcel(p);
    writeIntField(p, 1, code.format);
    writeStringField(p, 3, text);
    writeByteArrayField(p, 4, text.getBytes(StandardCharsets.UTF_8));
    String shown = text;
    int kind = 7;  // text
    if (lower.startsWith("http://") || lower.startsWith("https://")) {
      kind = 8;
      object(p, 11, out -> writeStringField(out, 2, text));
    } else if (lower.startsWith("mailto:")) {
      kind = 2;
      String[] parts = text.substring(7).split("\\?", 2);
      shown = parts[0];
      Uri query = Uri.parse("x://x?" + (parts.length > 1 ? parts[1] : ""));
      object(p, 7, out -> {
        writeIntField(out, 1, 0);
        writeStringField(out, 2, parts[0]);
        writeStringField(out, 3, query.getQueryParameter("subject"));
        writeStringField(out, 4, query.getQueryParameter("body"));
      });
    } else if (lower.startsWith("tel:")) {
      kind = 4;
      String number = shown = text.substring(4);
      object(p, 8, out -> {
        writeIntField(out, 1, 0);
        writeStringField(out, 2, number);
      });
    } else if (lower.startsWith("smsto:") || lower.startsWith("sms:")) {
      kind = 6;
      String[] parts = text.split(":", 3);
      shown = parts[1];
      object(p, 9, out -> {
        writeStringField(out, 1, parts.length > 2 ? parts[2] : "");
        writeStringField(out, 2, parts[1]);
      });
    } else if (lower.startsWith("wifi:")) {
      kind = 9;
      String[] found = new String[3];  // name, password, how it is encrypted
      Matcher m = WIFI.matcher(text.substring(5));
      while (m.find()) found["SPT".indexOf(m.group(1))] = m.group(2).replaceAll("\\\\(.)", "$1");
      shown = found[0];
      object(p, 10, out -> {
        writeStringField(out, 1, found[0]);
        writeStringField(out, 2, found[1]);
        writeIntField(out, 3, found[2] == null || found[2].equalsIgnoreCase("nopass") ? 1 : found[2].equalsIgnoreCase("WEP") ? 3 : 2);
      });
    } else if (lower.matches("geo:-?\\d+(\\.\\d+)?,-?\\d+(\\.\\d+)?([,?;].*)?")) {
      kind = 10;
      String[] at = text.substring(4).split("[,?;]");
      shown = at[0] + "," + at[1];
      object(p, 12, out -> {
        SafeParcels.writeDoubleField(out, 1, Double.parseDouble(at[0]));
        SafeParcels.writeDoubleField(out, 2, Double.parseDouble(at[1]));
      });
    } else if (text.matches("97[89]\\d{10}") && code.format == 1 << FORMATS.indexOf("ean13")) {
      kind = 3;
    } else if ((code.format & (1 << 5 | 1 << 6 | 1 << 9 | 1 << 10)) != 0) {  // those of shops
      kind = 5;
    }
    writeStringField(p, 2, shown);
    writeIntField(p, 6, kind);
    finishSafeParcel(p, o);
  }

  private static void object(Parcel p, int field, Consumer<Parcel> fields) {
    writeParcelableField(p, field, out -> {
      int o = beginSafeParcel(out);
      fields.accept(out);
      finishSafeParcel(out, o);
    });
  }

  /** {@code ModuleInstall}: which parts that Play services downloads when asked are there. */
  static final class Modules extends GmsBinder {
    private static final String CALLBACKS = "com.google.android.gms.common.moduleinstall.internal.IModuleInstallCallbacks";
    private static final Set<String> THERE = Set.of("vision.barcode", "mlkit.barcode.ui");
    private static final int UNKNOWN_MODULE = 46000;

    Modules() {
      super("com.google.android.gms.common.moduleinstall.internal.IModuleInstallService", List.of("moduleinstall 7"));
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      IBinder callback = data.readStrongBinder();
      if (code == 6) {  // a listener goes
        sendStatus(callback, STATUS_SUCCESS, null);
        return true;
      }
      if (code < 1 || code > 4) return false;
      SafeParcels.Fields request = readArgument(data);
      boolean there = request == null || request.objects(1).stream().allMatch(f -> THERE.contains(f.string(1)));
      int status = there || code == 1 ? STATUS_SUCCESS : UNKNOWN_MODULE;
      String message = status == 0 ? null : "UNKNOWN_MODULE";
      if (code == 4) {
        sendStatus(callback, status, message);
        return true;
      }
      send(callback, CALLBACKS, code, p -> {
        p.writeInt(1);
        writeStatus(p, status, message, null);
        p.writeInt(status == 0 ? 1 : 0);
        if (status != 0) return;
        int o = beginSafeParcel(p);
        if (code == 1) {
          writeBoolField(p, 1, there);
          writeIntField(p, 2, there ? 0 : 2);
        } else if (code == 2) {
          writeIntField(p, 1, 0);  // no session: nothing is left to download
          writeBoolField(p, 2, true);
        }  // and for 3 no screen to start
        finishSafeParcel(p, o);
      });
      return true;
    }
  }

  /** The {@code scan} command: the code for the screen that is up, else for the next one. */
  String command(String[] a) {
    if (a.length == 1) {
      synchronized (this) {
        return "scans=" + scans + " open=" + (open != null) + " next=" + (cancelNext ? "cancel" : next == null ? "none" : next.text);
      }
    }
    Code code = null;
    if (a[1].equals("code") && a.length > 2) {
      boolean named = a[2].startsWith("format=");
      int bit = named ? FORMATS.indexOf(a[2].substring(7)) : FORMATS.indexOf("qr");
      if (bit < 0 || named && a.length == 3) return USAGE;
      code = new Code(Utilities.rest(a, named ? 3 : 2), 1 << bit);
    } else if (!a[1].equals("cancel") || a.length > 2) {
      return USAGE;
    }
    Consumer<Code> screen;
    synchronized (this) {
      screen = open;
      if (screen == null) {
        next = code;
        cancelNext = code == null;
        return "ok";
      }
      if (code != null && !takes(code)) return "error: the app does not take that format";
    }
    Code read = code;
    new Handler(Looper.getMainLooper()).post(() -> screen.accept(read));
    return "ok";
  }
}
