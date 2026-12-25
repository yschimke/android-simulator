package ee.schimke.composeai.simulator.apksim.play.store;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import dev.apksim.plugin.ActivityResultHandler;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import ee.schimke.composeai.simulator.apksim.play.gms.Sheet;
import java.util.List;
import java.util.Set;

/**
 * In-app updates: the update the {@code update} command says there is, its screen, and its download. It is kept with
 * the app's data, so that an app which looks once, as it starts, finds it after a relaunch. No other version is
 * installed: an update that is through is no longer there, and the app stays as it was.
 */
final class AppUpdates {
  private static final String SERVICE = "com.google.android.play.core.appupdate.protocol.IAppUpdateService";
  private static final String CALLBACK = SERVICE + "Callback";
  private static final String UPDATE = "ee.schimke.composeai.simulator.play.UPDATE";
  private static final String USAGE = "usage: update | update available VERSION_CODE [flexible|immediate] [priority=0..5] "
      + "[staleness=DAYS] [size=BYTES] | update none | update flow ask|accept|cancel|fail | update download auto|hold | "
      + "update status pending|downloading [BYTES]|downloaded|installed|failed|canceled";

  // InstallStatus
  private static final int NONE = 0;
  private static final int PENDING = 1;
  private static final int DOWNLOADING = 2;
  private static final int INSTALLING = 3;
  private static final int INSTALLED = 4;
  private static final int FAILED = 5;
  private static final int CANCELED = 6;
  private static final int DOWNLOADED = 11;

  private static final int ERROR_INTERNAL = -100;  // InstallErrorCode
  private static final int ERROR_DOWNLOAD_NOT_PRESENT = -7;
  private static final int ERROR_INSTALL_IN_PROGRESS = -8;
  private static final int RESULT_IN_APP_UPDATE_FAILED = 1;
  private static final long STEP_MS = 500;

  private final Application app;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Runnable step = this::step;
  private String flow = PlayServices.context().testRun() ? "accept" : "ask";
  private boolean hold;
  private SharedPreferences store;

  AppUpdates(Application app) {
    this.app = app;
  }

  /** Not read before the app or a command asks: the app may not be ready to be asked for preferences as it starts. */
  private synchronized SharedPreferences store() {
    if (store != null) return store;
    store = app.getSharedPreferences("apksim.play.update", 0);
    int status = status();
    // The Play Store goes on without the app.
    if (status == INSTALLING) clear();
    else if (status == PENDING || status == DOWNLOADING) store.edit().putInt("status", DOWNLOADED).putLong("bytes", size()).apply();
    return store;
  }

  private boolean available() {
    return store().contains("version");
  }

  private int status() {
    return store().getInt("status", NONE);
  }

  private long size() {
    return store().getLong("size", 10_000_000);
  }

  /** The service the client binds: its calls are one way, and answered through a callback. */
  static final class Service extends GmsBinder {
    Service() {
      super(SERVICE, List.of());
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      if (code != 2 && code != 3) return false;
      data.readString();  // the app's package
      BillingService.bundle(data);  // the client's versions
      IBinder callback = data.readStrongBinder();
      AppUpdates now = PlayStore.updates();
      Bundle out = code == 2 ? now.info() : now.complete();
      send(callback, CALLBACK, code, p -> {
        p.writeInt(1);
        out.writeToParcel(p, 0);
      });
      return true;
    }
  }

  private synchronized Bundle info() {
    Bundle out = new Bundle();
    SharedPreferences s = store();
    out.putInt("error.code", 0);  // absent is an error
    out.putInt("version.code", s.getInt("version", 0));
    out.putInt("update.availability", !available() ? 1 : inProgress() ? 3 : 2);
    out.putInt("install.status", status());
    if (!available()) return out;
    if (s.contains("staleness")) out.putInt("client.version.staleness", s.getInt("staleness", 0));
    out.putInt("in.app.update.priority", s.getInt("priority", 0));
    out.putLong("bytes.downloaded", s.getLong("bytes", 0));
    out.putLong("total.bytes.to.download", size());
    String only = s.getString("only", "");
    if (!only.equals("immediate")) out.putParcelable("nonblocking.intent", screen(false));
    if (!only.equals("flexible")) out.putParcelable("blocking.intent", screen(true));
    return out;
  }

  private boolean inProgress() {
    int status = status();
    return status == PENDING || status == DOWNLOADING || status == DOWNLOADED || status == INSTALLING;
  }

  private PendingIntent screen(boolean immediate) {
    Intent screen = new Intent(UPDATE).setPackage(GmsPackages.PLAY_STORE).putExtra("immediate", immediate);
    return PendingIntent.getActivity(app, immediate ? 1 : 0, screen, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  boolean start(Activity over, Intent intent, ActivityResultHandler.ResultCallback answer) {
    if (!UPDATE.equals(intent.getAction()) || !GmsPackages.PLAY_STORE.equals(intent.getPackage())) return false;
    boolean immediate = intent.getBooleanExtra("immediate", false);
    if (!flow.equals("ask")) {
      end(flow, immediate, answer);
      return true;
    }
    String what = "Version code " + store().getInt("version", 0) + (immediate ? ", before going on." : ", while the app is used.")
        + "\n\nNothing is installed.";
    Sheet.<String>show(over, (sheet, done) -> sheet.setTitle("Play Store (made up)").setMessage(what)
        .setPositiveButton("Update", (d, w) -> done.accept("accept"))
        .setNegativeButton("No thanks", (d, w) -> done.accept(null)),
        tapped -> end(tapped == null ? "cancel" : tapped, immediate, answer));
    return true;
  }

  private void end(String how, boolean immediate, ActivityResultHandler.ResultCallback answer) {
    int code = !available() || how.equals("fail") ? RESULT_IN_APP_UPDATE_FAILED
        : how.equals("accept") ? Activity.RESULT_OK : Activity.RESULT_CANCELED;
    if (code == Activity.RESULT_OK) {
      if (immediate) clear();
      else if (!inProgress()) download();
    }
    answer.deliver(code, new Intent());
  }

  private void download() {
    move(PENDING, 0);
    goOn();
  }

  /** The next step of a download that is not held, in a while. */
  private void goOn() {
    main.removeCallbacks(step);
    if (!hold) main.postDelayed(step, STEP_MS);
  }

  private void step() {
    if (hold) return;
    if (status() == PENDING) {
      move(DOWNLOADING, size() / 2);
      goOn();
    } else if (status() == DOWNLOADING) {
      move(DOWNLOADED, size());
    }
  }

  private synchronized Bundle complete() {
    Bundle out = new Bundle();
    boolean there = status() == DOWNLOADED;
    out.putInt("error.code", there ? 0 : status() == INSTALLING ? ERROR_INSTALL_IN_PROGRESS : ERROR_DOWNLOAD_NOT_PRESENT);
    if (there) {
      move(INSTALLING, size());
      main.post(() -> {
        if (status() == INSTALLING) move(INSTALLED, size());
      });
    }
    return out;
  }

  /** A step of the update, which the app's listeners hear. The last ones end it. */
  private synchronized void move(int status, long bytes) {
    Intent state = new Intent("com.google.android.play.core.install.ACTION_INSTALL_STATUS").setPackage(app.getPackageName())
        .putExtra("package.name", app.getPackageName()).putExtra("install.status", status)
        .putExtra("error.code", status == FAILED ? ERROR_INTERNAL : 0)
        .putExtra("bytes.downloaded", bytes).putExtra("total.bytes.to.download", size());
    if (status == INSTALLED) clear();
    else if (status == FAILED || status == CANCELED) store().edit().remove("status").remove("bytes").apply();
    else store().edit().putInt("status", status).putLong("bytes", bytes).apply();
    app.sendBroadcast(state);
  }

  private void clear() {
    store().edit().clear().apply();
  }

  // The `update` command: what the Play Store has, and what happens to a download

  synchronized String command(String[] a) {
    try {
      switch (a.length > 1 ? a[1] : "") {
        case "" -> {
          return describe();
        }
        case "available" -> {
          return describe(a);
        }
        case "none" -> clear();
        case "flow" -> {
          if (a.length != 3 || !Set.of("ask", "accept", "cancel", "fail").contains(a[2])) return USAGE;
          flow = a[2];
        }
        case "download" -> {
          if (a.length != 3 || !Set.of("auto", "hold").contains(a[2])) return USAGE;
          hold = a[2].equals("hold");
          goOn();
        }
        case "status" -> {
          int status = switch (a.length > 2 ? a[2] : "") {
            case "pending" -> PENDING;
            case "downloading" -> DOWNLOADING;
            case "downloaded" -> DOWNLOADED;
            case "installed" -> INSTALLED;
            case "failed" -> FAILED;
            case "canceled" -> CANCELED;
            default -> NONE;
          };
          if (status == NONE || a.length > (status == DOWNLOADING ? 4 : 3)) return USAGE;
          if (!available()) return "error: there is no update (update available VERSION_CODE)";
          long bytes = a.length == 4 ? Long.parseLong(a[3]) : status == PENDING || status == DOWNLOADING ? 0 : size();
          if (bytes < 0 || bytes > size()) return "error: the update has " + size() + " bytes";
          move(status, bytes);
        }
        default -> {
          return USAGE;
        }
      }
      return "ok";
    } catch (NumberFormatException e) {
      return USAGE;
    }
  }

  /** {@code update available}. */
  private String describe(String[] a) {
    if (a.length < 3) return USAGE;
    SharedPreferences.Editor e = store().edit().clear().putInt("version", Integer.parseInt(a[2]));
    for (int i = 3; i < a.length; i++) {
      String[] named = a[i].split("=", 2);
      if (named.length == 1) {
        if (!Set.of("flexible", "immediate").contains(a[i])) return USAGE;
        e.putString("only", a[i]);
        continue;
      }
      switch (named[0]) {
        case "priority" -> e.putInt("priority", (int) within(named[1], 5));
        case "staleness" -> e.putInt("staleness", (int) within(named[1], Integer.MAX_VALUE));
        case "size" -> e.putLong("size", within(named[1], Long.MAX_VALUE));
        default -> {
          return USAGE;
        }
      }
    }
    e.apply();
    return "ok";
  }

  private static long within(String number, long most) {
    long n = Long.parseLong(number);
    if (n < 0 || n > most) throw new NumberFormatException();
    return n;
  }

  private String describe() {
    SharedPreferences s = store();
    String now = switch (status()) {
      case PENDING -> "pending";
      case DOWNLOADING -> "downloading " + s.getLong("bytes", 0) + "/" + size();
      case DOWNLOADED -> "downloaded";
      case INSTALLING -> "installing";
      default -> "not started";
    };
    return "available=" + (available() ? s.getInt("version", 0) + " types=" + s.getString("only", "flexible,immediate") + " status=" + now : "none")
        + " flow=" + flow + " download=" + (hold ? "hold" : "auto");
  }
}
