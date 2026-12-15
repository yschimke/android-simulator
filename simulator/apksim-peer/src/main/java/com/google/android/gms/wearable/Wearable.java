package com.google.android.gms.wearable;

import android.app.Activity;
import android.content.Context;
import com.google.android.gms.common.api.Api;
import ee.schimke.composeai.simulator.DataLayer;
import ee.schimke.composeai.simulator.apksim.InertClient;

/**
 * Play services' {@code Wearable}, as apksim's peer serves it: put in front of the app's class
 * loader by {@link ee.schimke.composeai.simulator.apksim.PeerBoot}, so the app's own copy is never
 * loaded, and every {@code getXClient} answers with the shared Data Layer's client, as the
 * Robolectric simulator's {@code ShadowWearable} does.
 *
 * <p>The nested {@link WearableOptions} is declared only so this source compiles: the build drops
 * its class file, and the app's own resolves. {@link #API} is what {@code GoogleApi}'s constructor
 * reads; it builds an {@link InertClient}. The legacy {@code GoogleApiClient} APIs ({@code
 * DataApi}, {@code MessageApi}, ...) are null here.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
public class Wearable {
  public static final Api API =
      new Api(
          "Wearable.API (android-simulator apksim)",
          new Api.AbstractClientBuilder() {
            @Override
            public Api.Client buildClient(
                Context context,
                android.os.Looper looper,
                com.google.android.gms.common.internal.ClientSettings settings,
                Object options,
                com.google.android.gms.common.api.internal.ConnectionCallbacks callbacks,
                com.google.android.gms.common.api.internal.OnConnectionFailedListener failed) {
              return InertClient.create();
            }
          },
          new Api.ClientKey());

  public static final DataApi DataApi = null;
  public static final CapabilityApi CapabilityApi = null;
  public static final MessageApi MessageApi = null;
  public static final NodeApi NodeApi = null;
  public static final ChannelApi ChannelApi = null;

  private Wearable() {}

  public static DataClient getDataClient(Context c) {
    return (DataClient) DataLayer.get().dataClient(c);
  }

  public static DataClient getDataClient(Activity c) {
    return (DataClient) DataLayer.get().dataClient(c);
  }

  public static DataClient getDataClient(Context c, WearableOptions o) {
    return getDataClient(c);
  }

  public static DataClient getDataClient(Activity c, WearableOptions o) {
    return getDataClient(c);
  }

  public static MessageClient getMessageClient(Context c) {
    return (MessageClient) DataLayer.get().messageClient(c);
  }

  public static MessageClient getMessageClient(Activity c) {
    return (MessageClient) DataLayer.get().messageClient(c);
  }

  public static MessageClient getMessageClient(Context c, WearableOptions o) {
    return getMessageClient(c);
  }

  public static MessageClient getMessageClient(Activity c, WearableOptions o) {
    return getMessageClient(c);
  }

  public static NodeClient getNodeClient(Context c) {
    return (NodeClient) DataLayer.get().nodeClient(c);
  }

  public static NodeClient getNodeClient(Activity c) {
    return (NodeClient) DataLayer.get().nodeClient(c);
  }

  public static NodeClient getNodeClient(Context c, WearableOptions o) {
    return getNodeClient(c);
  }

  public static NodeClient getNodeClient(Activity c, WearableOptions o) {
    return getNodeClient(c);
  }

  public static CapabilityClient getCapabilityClient(Context c) {
    return (CapabilityClient) DataLayer.get().capabilityClient(c);
  }

  public static CapabilityClient getCapabilityClient(Activity c) {
    return (CapabilityClient) DataLayer.get().capabilityClient(c);
  }

  public static CapabilityClient getCapabilityClient(Context c, WearableOptions o) {
    return getCapabilityClient(c);
  }

  public static CapabilityClient getCapabilityClient(Activity c, WearableOptions o) {
    return getCapabilityClient(c);
  }

  public static ChannelClient getChannelClient(Context c) {
    return (ChannelClient) DataLayer.get().channelClient(c);
  }

  public static ChannelClient getChannelClient(Activity c) {
    return (ChannelClient) DataLayer.get().channelClient(c);
  }

  public static ChannelClient getChannelClient(Context c, WearableOptions o) {
    return getChannelClient(c);
  }

  public static ChannelClient getChannelClient(Activity c, WearableOptions o) {
    return getChannelClient(c);
  }

  /** Declared to compile; not shipped (the build drops its class file). */
  public static final class WearableOptions {}
}
