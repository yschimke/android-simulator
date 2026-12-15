package com.google.android.gms.wearable;

import android.app.Activity;
import android.content.Context;
import spike.wear.SpikeClients;

/**
 * Replaces Play services' Wearable on apksim's boot classpath: the boot class loader is asked
 * first, so the app's own copy of this class is never loaded. Message and node clients join the
 * sim-transport/1 hub named by the spike.hub system property. Spike: the Api fields
 * (DataApi, MessageApi, ...), the WearableOptions overloads (javac cannot name the nested class
 * of the class it replaces; a dex-level rewrite could) and the data, capability and channel
 * clients are left out.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
public class Wearable {
  /** GoogleApi's constructor reads it; never connected, since no client here talks to Play services. */
  public static final com.google.android.gms.common.api.Api API =
      new com.google.android.gms.common.api.Api("Wearable.API (apksim spike)",
          new com.google.android.gms.common.api.Api.AbstractClientBuilder() {
            @Override
            public com.google.android.gms.common.api.Api.Client buildClient(android.content.Context c,
                android.os.Looper l, com.google.android.gms.common.internal.ClientSettings s, Object o,
                com.google.android.gms.common.api.internal.ConnectionCallbacks cb,
                com.google.android.gms.common.api.internal.OnConnectionFailedListener fl) {
              return spike.wear.SpikeClients.inertClient();
            }
          },
          new com.google.android.gms.common.api.Api.ClientKey());
  public static MessageClient getMessageClient(Context c) { return SpikeClients.messages(c); }
  public static MessageClient getMessageClient(Activity c) { return SpikeClients.messages(c); }

  public static NodeClient getNodeClient(Context c) { return SpikeClients.nodes(c); }
  public static NodeClient getNodeClient(Activity c) { return SpikeClients.nodes(c); }

  public static DataClient getDataClient(Context c) { throw unsupported("DataClient"); }
  public static DataClient getDataClient(Activity c) { throw unsupported("DataClient"); }
  public static CapabilityClient getCapabilityClient(Context c) { throw unsupported("CapabilityClient"); }
  public static CapabilityClient getCapabilityClient(Activity c) { throw unsupported("CapabilityClient"); }
  public static ChannelClient getChannelClient(Context c) { throw unsupported("ChannelClient"); }
  public static ChannelClient getChannelClient(Activity c) { throw unsupported("ChannelClient"); }

  static UnsupportedOperationException unsupported(String what) {
    return new UnsupportedOperationException("apksim spike shim: no " + what);
  }
}
