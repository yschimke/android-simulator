package ee.schimke.composeai.samples.play.nearby;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.BandwidthInfo;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;
import com.google.android.gms.tasks.Task;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Advertises and discovers, connects to what it finds, and shows what it hears. */
public final class MainActivity extends Activity {
  static final String SERVICE = "ee.schimke.composeai.samples.play.nearby";
  final List<String> heard = new ArrayList<>();
  final List<Payload> received = new ArrayList<>();
  final List<PayloadTransferUpdate> updates = new ArrayList<>();
  ConnectionsClient nearby;
  boolean accepts = true;
  String endpoint;
  private TextView log;

  final PayloadCallback payloads = new PayloadCallback() {
    @Override
    public void onPayloadReceived(String from, Payload p) {
      received.add(p);
      say("payload " + p.getType() + (p.asBytes() == null ? "" : " " + new String(p.asBytes(), StandardCharsets.UTF_8)));
    }

    @Override
    public void onPayloadTransferUpdate(String from, PayloadTransferUpdate u) {
      updates.add(u);
      if (u.getStatus() != PayloadTransferUpdate.Status.IN_PROGRESS) say("transfer " + u.getStatus() + " " + u.getBytesTransferred() + "/" + u.getTotalBytes());
    }
  };

  final ConnectionLifecycleCallback lifecycle = new ConnectionLifecycleCallback() {
    @Override
    public void onConnectionInitiated(String id, ConnectionInfo info) {
      endpoint = id;
      say((info.isIncomingConnection() ? "asked by " : "asking ") + info.getEndpointName() + " " + info.getAuthenticationDigits().length());
      if (accepts) nearby.acceptConnection(id, payloads);
    }

    @Override
    public void onConnectionResult(String id, ConnectionResolution result) {
      say("result " + result.getStatus().getStatusCode());
    }

    @Override
    public void onBandwidthChanged(String id, BandwidthInfo info) {
      say("bandwidth " + info.getQuality());
    }

    @Override
    public void onDisconnected(String id) {
      say("disconnected");
    }
  };

  final EndpointDiscoveryCallback discovery = new EndpointDiscoveryCallback() {
    @Override
    public void onEndpointFound(String id, DiscoveredEndpointInfo info) {
      endpoint = id;
      say("found " + info.getEndpointName() + " " + info.getServiceId());
    }

    @Override
    public void onEndpointLost(String id) {
      say("lost");
    }
  };

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    nearby = Nearby.getConnectionsClient(this);
    LinearLayout all = new LinearLayout(this);
    all.setOrientation(LinearLayout.VERTICAL);
    all.setFitsSystemWindows(true);
    button(all, "ADVERTISE", () -> told("advertise", advertise()));
    button(all, "DISCOVER", () -> told("discover", discover()));
    button(all, "CONNECT", () -> told("connect", connect()));
    button(all, "SEND", () -> told("send", nearby.sendPayload(endpoint, Payload.fromBytes("hello".getBytes(StandardCharsets.UTF_8)))));
    button(all, "STOP", () -> nearby.stopAllEndpoints());
    log = new TextView(this);
    all.addView(log);
    setContentView(all);
  }

  private void button(LinearLayout in, String text, Runnable action) {
    Button b = new Button(this);
    b.setText(text);
    b.setOnClickListener(v -> action.run());
    in.addView(b);
  }

  Task<Void> advertise() {
    return nearby.startAdvertising("This phone", SERVICE, lifecycle, new AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build());
  }

  Task<Void> discover() {
    return discover(Strategy.P2P_CLUSTER);
  }

  Task<Void> discover(Strategy strategy) {
    return nearby.startDiscovery(SERVICE, discovery, new DiscoveryOptions.Builder().setStrategy(strategy).build());
  }

  Task<Void> connect() {
    return nearby.requestConnection("This phone", String.valueOf(endpoint), lifecycle);
  }

  void told(String what, Task<Void> task) {
    task.addOnCompleteListener(t -> {
      int code = t.getException() instanceof ApiException e ? e.getStatusCode() : t.isSuccessful() ? 0 : -1;
      say(what + " " + code);
    });
  }

  void say(String what) {
    heard.add(what);
    log.setText(String.join("\n", heard));
  }
}
