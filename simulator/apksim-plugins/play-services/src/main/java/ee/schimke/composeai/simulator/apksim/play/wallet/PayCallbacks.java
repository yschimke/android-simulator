package ee.schimke.composeai.simulator.apksim.play.wallet;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeByteArrayField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/** One question to the app's BasePaymentDataCallbacksService, which Play services binds and sends a message. */
final class PayCallbacks extends Handler implements ServiceConnection {
  static final String ACTION = "com.google.android.gms.wallet.callback.PAYMENT_DATA_CALLBACKS";
  static final int AUTHORIZED = 1;  // with a PaymentData
  static final int CHANGED = 2;  // with an IntermediatePaymentData
  private static final int OK = 1;
  /** Ours: an app that never answers would otherwise hang without a word. */
  private static final long PATIENCE_MS = 30_000;

  private final Application app;
  private final int kind;
  private final JSONObject question;
  private Consumer<JSONObject> then;  // null once told

  private PayCallbacks(Application app, int kind, JSONObject question, Consumer<JSONObject> then) {
    super(Looper.getMainLooper());
    this.app = app;
    this.kind = kind;
    this.question = question;
    this.then = then;
  }

  /** Gives {@code then} the app's answer, null when it failed. False when the app has no such service. */
  static boolean ask(Application app, int kind, JSONObject question, Consumer<JSONObject> then) {
    Intent service = new Intent(ACTION).setPackage(app.getPackageName());
    ResolveInfo found = app.getPackageManager().resolveService(service, 0);
    if (found == null) return false;
    service.setClassName(found.serviceInfo.packageName, found.serviceInfo.name);
    PayCallbacks asked = new PayCallbacks(app, kind, question, then);
    if (!app.bindService(service, asked, Context.BIND_AUTO_CREATE)) return false;
    asked.postDelayed(asked::tooLate, PATIENCE_MS);
    return true;
  }

  @Override
  public void onServiceConnected(ComponentName name, IBinder service) {
    byte[] asked = SafeParcels.bytes(p -> {
      if (kind == AUTHORIZED) {
        Payment.writePaymentData(p, question.toString());
        return;
      }
      int o = beginSafeParcel(p);
      writeStringField(p, 1, question.toString());
      SafeParcels.writeParcelableField(p, 2, out -> new Bundle().writeToParcel(out, 0));
      finishSafeParcel(p, o);
    });
    Message message = Message.obtain();
    message.replyTo = new Messenger(this);
    message.getData().putString("message_task_tag", "apksim");
    message.getData().putByteArray("extra_callback_input", SafeParcels.bytes(p -> {
      int o = beginSafeParcel(p);
      writeIntField(p, 1, kind);
      writeByteArrayField(p, 2, asked);
      finishSafeParcel(p, o);
    }));
    try {
      new Messenger(service).send(message);
    } catch (RemoteException gone) {
      tell(null);
    }
  }

  @Override
  public void onServiceDisconnected(ComponentName name) {
    tell(null);
  }

  @Override
  public void handleMessage(Message message) {
    byte[] answer = message.getData().getByteArray("extra_callback_output");
    if (answer == null) return;
    SafeParcels.Fields output = SafeParcels.read(answer);
    try {
      byte[] result = output.bytes(3);
      if (output.integer(2, 0) == OK && result != null) {
        tell(new JSONObject(SafeParcels.read(result).string(1)));
        return;
      }
      System.err.println("[apksim] Google Pay: the app's callback failed: " + output.string(4));
    } catch (JSONException e) {
      System.err.println("[apksim] Google Pay: the app's callback did not answer with JSON: " + e.getMessage());
    }
    tell(null);
  }

  private void tooLate() {
    if (then == null) return;
    System.err.println("[apksim] Google Pay: the app's callback did not answer within " + PATIENCE_MS / 1000 + " seconds");
    tell(null);
  }

  private void tell(JSONObject answer) {
    Consumer<JSONObject> now = then;
    if (now == null) return;
    then = null;
    removeCallbacksAndMessages(null);
    app.unbindService(this);
    now.accept(answer);
  }
}
