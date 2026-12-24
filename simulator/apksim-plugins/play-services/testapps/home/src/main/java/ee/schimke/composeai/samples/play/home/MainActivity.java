package ee.schimke.composeai.samples.play.home;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentSender;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.home.matter.Matter;
import com.google.android.gms.home.matter.commissioning.CommissioningRequest;
import com.google.android.gms.home.matter.commissioning.CommissioningResult;
import com.google.android.gms.home.matter.commissioning.CommissioningWindow;
import com.google.android.gms.home.matter.commissioning.ShareDeviceRequest;
import com.google.android.gms.home.matter.common.DeviceDescriptor;
import com.google.android.gms.home.matter.common.Discriminator;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.threadnetwork.IntentSenderResult;
import com.google.android.gms.threadnetwork.ThreadNetwork;
import com.google.android.gms.threadnetwork.ThreadNetworkClient;
import com.google.android.gms.threadnetwork.ThreadNetworkCredentials;
import java.util.List;
import java.util.function.Function;

/** Matter devices to add and share, and Thread networks to read, with in one line what was last heard. */
public final class MainActivity extends Activity {
  private static final int ADD = 1;
  private static final int SHARE = 2;
  private static final int NETWORK = 3;
  private static final int NETWORKS = 4;
  static final String CODE = "MT:Y.K9042C00KA0648G00";

  volatile String result;
  private TextView last;
  ThreadNetworkClient thread;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setFitsSystemWindows(true);
    last = new TextView(this);
    column.addView(last);
    thread = ThreadNetwork.getClient(this);
    button(column, "Add device", () -> add(CommissioningRequest.builder().setOnboardingPayload(CODE).setDeviceNameHint("Lamp").build()));
    button(column, "Add to my home", () -> add(CommissioningRequest.builder().setCommissioningService(new ComponentName(this, Adding.class)).build()));
    button(column, "Share device", this::share);
    button(column, "Thread network", this::preferred);
    setContentView(column);
  }

  private void button(LinearLayout column, String text, Runnable action) {
    Button b = new Button(this);
    b.setText(text);
    b.setOnClickListener(v -> action.run());
    column.addView(b);
  }

  private void say(String line) {
    result = line;
    last.setText(line);
  }

  void add(CommissioningRequest request) {
    start(Matter.getCommissioningClient(this).commissionDevice(request), s -> s, ADD);
  }

  void share() {
    start(Matter.getCommissioningClient(this).shareDevice(ShareDeviceRequest.builder().setDeviceName("Lamp")
        .setDeviceDescriptor(DeviceDescriptor.builder().setVendorId(0xFFF1).setProductId(0x8000).build())
        .setCommissioningWindow(CommissioningWindow.builder().setDiscriminator(Discriminator.forLongValue(3840)).setPasscode(20202021)
            .setWindowOpenMillis(System.currentTimeMillis()).setDurationSeconds(180).build()).build()), s -> s, SHARE);
  }

  void preferred() {
    network(thread.getPreferredCredentials(), NETWORK);
  }

  void network(byte[] extendedPanId) {
    network(thread.getCredentialsByExtendedPanId(extendedPanId), NETWORK);
  }

  void networks(Task<IntentSenderResult> all) {
    network(all, NETWORKS);
  }

  private void network(Task<IntentSenderResult> asked, int request) {
    start(asked, IntentSenderResult::getIntentSender, request);
  }

  private <T> void start(Task<T> asked, Function<T, IntentSender> sender, int request) {
    asked.addOnCompleteListener(t -> {
      if (!t.isSuccessful()) {
        say(of(t));
        return;
      }
      IntentSender found = sender.apply(t.getResult());
      if (found == null) {
        say("none");
        return;
      }
      try {
        startIntentSenderForResult(found, request, null, 0, 0, 0);
      } catch (IntentSender.SendIntentException e) {
        say("" + e);
      }
    });
  }

  void hear(Task<?> task) {
    task.addOnCompleteListener(t -> say(of(t)));
  }

  private static String of(Task<?> task) {
    if (!task.isSuccessful()) return task.getException() instanceof ApiException e ? "error " + e.getStatusCode() : "" + task.getException();
    return task.getResult() instanceof List<?> l ? names(l) : "ok " + task.getResult();
  }

  private static String names(List<?> networks) {
    return networks.stream().map(n -> ((ThreadNetworkCredentials) n).getNetworkName()).toList().toString();
  }

  @Override
  protected void onActivityResult(int request, int code, Intent data) {
    super.onActivityResult(request, code, data);
    switch (request) {
      case ADD -> {
        try {
          CommissioningResult added = CommissioningResult.fromIntentSenderResult(code, data);
          DeviceDescriptor is = added.getCommissionedDeviceDescriptor();
          say("added " + added.getDeviceName() + " " + is.getVendorId() + " " + is.getProductId() + " " + is.getDeviceType() + " in "
              + (added.getRoom() == null ? null : added.getRoom().getName()) + " token " + added.getToken());
        } catch (ApiException e) {
          say("not added " + e.getStatusCode());
        }
      }
      case SHARE -> say("shared " + code);
      case NETWORK -> say(code != RESULT_OK ? "refused" : "network " + ThreadNetworkCredentials.fromIntentSenderResultData(data).getNetworkName());
      default -> say(code != RESULT_OK ? "refused" : "networks " + names(ThreadNetworkCredentials.parseListFromIntentSenderResultData(data)));
    }
  }
}
