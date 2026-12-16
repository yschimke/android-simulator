package ee.schimke.composeai.simulator;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import com.google.android.gms.common.api.GoogleApi;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.Asset;
import com.google.android.gms.wearable.CapabilityClient;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.ChannelClient;
import com.google.android.gms.wearable.DataClient;
import com.google.android.gms.wearable.DataItem;
import com.google.android.gms.wearable.DataItemAsset;
import com.google.android.gms.wearable.DataItemBuffer;
import com.google.android.gms.wearable.MessageClient;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.NodeClient;
import com.google.android.gms.wearable.PutDataRequest;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The five Wearable clients {@link ee.schimke.composeai.simulator.shadows.gms.ShadowWearable} hands the app, each a subclass of Play services'
 * own abstract client (the app's copy, from its APK) answering from {@link DataLayer}, plus the
 * small value types they return. No task is complete when the app gets it: each completes on the
 * main looper's next turn ({@link DeferredTasks}), with an off-main fallback if the main thread
 * blocks waiting on it, or for {@code sendRequest} and {@code sendFile} when the work is done.
 * On a device without the Wearable API ({@link DataLayer#off}: a phone with no Wear OS companion
 * app) every call fails instead, as Play services fails it.
 *
 * <p>Compiled against {@code gmsStubs}; nothing here may be loaded outside the sandbox.
 */
public final class DataLayerClients {

  static final class Data extends DataClient {
    private final DataLayer node;

    Data(Context context, DataLayer node) {
      super(context, GoogleApi.Settings.DEFAULT_SETTINGS);
      this.node = node;
    }

    @Override
    public Task<DataItem> putDataItem(PutDataRequest request) {
      if (node.off()) return node.unavailable("putDataItem");
      byte[] data = request.getData();
      if (data != null && data.length > DataLayer.MAX_DATA_ITEM_BYTES) {
        return node.laterFailure(
            DataLayer.status(DataLayer.DATA_ITEM_TOO_LARGE, "DATA_ITEM_TOO_LARGE"));
      }
      return node.later(new SimItem(node.put(request)));
    }

    @Override
    public Task<DataItem> getDataItem(Uri uri) {
      if (node.off()) return node.unavailable("getDataItem");
      // One item names its node: Play services fails a wildcard or a missing one.
      String host = uri.getHost();
      if (host == null || host.isEmpty() || host.equals("*")) {
        return node.laterFailure(DataLayer.status(DataLayer.ERROR, "ERROR"));
      }
      List<DataLayer.Item> found = node.items(uri, FILTER_LITERAL);
      return node.later(found.isEmpty() ? null : new SimItem(found.get(0)));
    }

    @Override
    public Task<DataItemBuffer> getDataItems() {
      if (node.off()) return node.unavailable("getDataItems");
      return node.later(DataLayer.itemBuffer(node.items(null, FILTER_LITERAL)));
    }

    @Override
    public Task<DataItemBuffer> getDataItems(Uri uri) {
      if (node.off()) return node.unavailable("getDataItems");
      return getDataItems(uri, FILTER_LITERAL);
    }

    @Override
    public Task<DataItemBuffer> getDataItems(Uri uri, int filterType) {
      if (node.off()) return node.unavailable("getDataItems");
      if (!"wear".equals(uri.getScheme())) {
        return node.laterFailure(DataLayer.status(DataLayer.INTERNAL_ERROR, ""));
      }
      return node.later(DataLayer.itemBuffer(node.items(uri, filterType)));
    }

    @Override
    public Task<Integer> deleteDataItems(Uri uri) {
      if (node.off()) return node.unavailable("deleteDataItems");
      return deleteDataItems(uri, FILTER_LITERAL);
    }

    @Override
    public Task<Integer> deleteDataItems(Uri uri, int filterType) {
      if (node.off()) return node.unavailable("deleteDataItems");
      return node.later(node.delete(uri, filterType));
    }

    @Override
    public Task<GetFdForAssetResponse> getFdForAsset(Asset asset) {
      if (node.off()) return node.unavailable("getFdForAsset");
      // Only an asset of a stored item (its digest) can be read back, as on a device.
      if (asset.getDigest() == null) throw new IllegalArgumentException("invalid asset");
      return fdFor(asset.getDigest());
    }

    @Override
    public Task<GetFdForAssetResponse> getFdForAsset(DataItemAsset asset) {
      if (node.off()) return node.unavailable("getFdForAsset");
      return fdFor(asset.getId());
    }

    private Task<GetFdForAssetResponse> fdFor(String digest) {
      byte[] bytes = node.asset(digest);
      if (bytes == null) return node.laterFailure(DataLayer.assetUnavailable(digest));
      return node.later(new AssetResponse(bytes));
    }

    @Override
    public Task<Void> addListener(OnDataChangedListener listener) {
      if (node.off()) return node.unavailable("addListener");
      node.dataListeners.add(new DataLayer.Registration<>(listener, null, FILTER_LITERAL));
      return node.later(null);
    }

    @Override
    public Task<Void> addListener(OnDataChangedListener listener, Uri uri, int filterType) {
      if (node.off()) return node.unavailable("addListener");
      node.dataListeners.add(new DataLayer.Registration<>(listener, uri, filterType));
      return node.later(null);
    }

    @Override
    public Task<Boolean> removeListener(OnDataChangedListener listener) {
      if (node.off()) return node.unavailable("removeListener");
      return node.later(node.dataListeners.removeIf(r -> r.listener == listener));
    }
  }

  static final class Messages extends MessageClient {
    private final DataLayer node;

    Messages(Context context, DataLayer node) {
      super(context, GoogleApi.Settings.DEFAULT_SETTINGS);
      this.node = node;
    }

    @Override
    public Task<Integer> sendMessage(String nodeId, String path, byte[] data) {
      if (node.off()) return node.unavailable("sendMessage");
      return node.sendMessage(nodeId, path, data);
    }

    @Override
    public Task<byte[]> sendRequest(String nodeId, String path, byte[] data) {
      if (node.off()) return node.unavailable("sendRequest");
      return node.sendRequest(nodeId, path, data);
    }

    @Override
    public Task<Void> addListener(OnMessageReceivedListener listener) {
      if (node.off()) return node.unavailable("addListener");
      node.messageListeners.add(new DataLayer.Registration<>(listener, null, FILTER_LITERAL));
      return node.later(null);
    }

    @Override
    public Task<Void> addListener(OnMessageReceivedListener listener, Uri uri, int filterType) {
      if (node.off()) return node.unavailable("addListener");
      node.messageListeners.add(new DataLayer.Registration<>(listener, uri, filterType));
      return node.later(null);
    }

    @Override
    public Task<Boolean> removeListener(OnMessageReceivedListener listener) {
      if (node.off()) return node.unavailable("removeListener");
      return node.later(node.messageListeners.removeIf(r -> r.listener == listener));
    }

    @Override
    public Task<Void> addRpcService(RpcService service, String path) {
      if (node.off()) return node.unavailable("addRpcService");
      node.rpcServices.put(service, path);
      return node.later(null);
    }

    @Override
    public Task<Void> addRpcService(RpcService service, String path, String nodeId) {
      if (node.off()) return node.unavailable("addRpcService");
      return addRpcService(service, path);
    }

    @Override
    public Task<Boolean> removeRpcService(RpcService service) {
      if (node.off()) return node.unavailable("removeRpcService");
      return node.later(node.rpcServices.remove(service) != null);
    }
  }

  static final class Nodes extends NodeClient {
    private final DataLayer node;

    Nodes(Context context, DataLayer node) {
      super(context, GoogleApi.Settings.DEFAULT_SETTINGS);
      this.node = node;
    }

    @Override
    public Task<Node> getLocalNode() {
      if (node.off()) return node.unavailable("getLocalNode");
      return node.later(node.localNode());
    }

    @Override
    public Task<List<Node>> getConnectedNodes() {
      if (node.off()) return node.unavailable("getConnectedNodes");
      return node.later(node.connectedNodes());
    }

    @Override
    public Task<String> getCompanionPackageForNode(String nodeId) {
      if (node.off()) return node.unavailable("getCompanionPackageForNode");
      String companion = node.companionPackage(nodeId);
      if (companion == null && node.isWatch()) {
        // A watch's Play services refuses a node that is not its phone, itself included.
        return node.laterFailure(DataLayer.status(DataLayer.DEVELOPER_ERROR, "DEVELOPER_ERROR"));
      }
      return node.later(companion);
    }

    @Override
    public Task<String> getNodeId(String address) {
      if (node.off()) return node.unavailable("getNodeId");
      // No Bluetooth address maps to a node here.
      return node.laterFailure(DataLayer.status(DataLayer.ERROR, "ERROR"));
    }
  }

  static final class Capabilities extends CapabilityClient {
    private final DataLayer node;

    Capabilities(Context context, DataLayer node) {
      super(context, GoogleApi.Settings.DEFAULT_SETTINGS);
      this.node = node;
    }

    @Override
    public Task<CapabilityInfo> getCapability(String name, int nodeFilter) {
      if (node.off()) return node.unavailable("getCapability");
      return node.later(node.capability(name));
    }

    @Override
    public Task<Map<String, CapabilityInfo>> getAllCapabilities(int nodeFilter) {
      if (node.off()) return node.unavailable("getAllCapabilities");
      return node.later(node.allCapabilities());
    }

    @Override
    public Task<Void> addLocalCapability(String name) {
      if (node.off()) return node.unavailable("addLocalCapability");
      if (!node.setLocalCapability(name, true)) {
        return node.laterFailure(
            DataLayer.status(DataLayer.DUPLICATE_CAPABILITY, "DUPLICATE_CAPABILITY"));
      }
      return node.later(null);
    }

    @Override
    public Task<Void> removeLocalCapability(String name) {
      if (node.off()) return node.unavailable("removeLocalCapability");
      if (!node.setLocalCapability(name, false)) {
        return node.laterFailure(
            DataLayer.status(DataLayer.UNKNOWN_CAPABILITY, "UNKNOWN_CAPABILITY"));
      }
      return node.later(null);
    }

    @Override
    public Task<Void> addListener(OnCapabilityChangedListener listener, String name) {
      if (node.off()) return node.unavailable("addListener");
      node.capabilityListeners.add(new DataLayer.Registration<>(listener, null, FILTER_LITERAL));
      node.capabilityNames.put(listener, name);
      return node.later(null);
    }

    @Override
    public Task<Void> addListener(OnCapabilityChangedListener listener, Uri uri, int filterType) {
      if (node.off()) return node.unavailable("addListener");
      node.capabilityListeners.add(new DataLayer.Registration<>(listener, uri, filterType));
      return node.later(null);
    }

    @Override
    public Task<Boolean> removeListener(OnCapabilityChangedListener listener, String name) {
      if (node.off()) return node.unavailable("removeListener");
      return removeListener(listener);
    }

    @Override
    public Task<Boolean> removeListener(OnCapabilityChangedListener listener) {
      if (node.off()) return node.unavailable("removeListener");
      node.capabilityNames.remove(listener);
      return node.later(node.capabilityListeners.removeIf(r -> r.listener == listener));
    }
  }

  static final class Channels extends ChannelClient {
    private final DataLayer node;

    Channels(Context context, DataLayer node) {
      super(context, GoogleApi.Settings.DEFAULT_SETTINGS);
      this.node = node;
    }

    @Override
    public Task<Channel> openChannel(String nodeId, String path) {
      if (node.off()) return node.unavailable("openChannel");
      return node.channels.open(nodeId, path);
    }

    @Override
    public Task<Void> registerChannelCallback(ChannelCallback callback) {
      if (node.off()) return node.unavailable("registerChannelCallback");
      return node.channels.register(null, callback);
    }

    @Override
    public Task<Void> registerChannelCallback(Channel channel, ChannelCallback callback) {
      if (node.off()) return node.unavailable("registerChannelCallback");
      return node.channels.register(channel, callback);
    }

    @Override
    public Task<Boolean> unregisterChannelCallback(ChannelCallback callback) {
      if (node.off()) return node.unavailable("unregisterChannelCallback");
      return node.channels.unregister(null, callback);
    }

    @Override
    public Task<Boolean> unregisterChannelCallback(Channel channel, ChannelCallback callback) {
      if (node.off()) return node.unavailable("unregisterChannelCallback");
      return node.channels.unregister(channel, callback);
    }

    @Override
    public Task<Void> close(Channel channel) {
      if (node.off()) return node.unavailable("close");
      return node.channels.close(channel, 0);
    }

    @Override
    public Task<Void> close(Channel channel, int errorCode) {
      if (node.off()) return node.unavailable("close");
      return node.channels.close(channel, errorCode);
    }

    @Override
    public Task<InputStream> getInputStream(Channel channel) {
      if (node.off()) return node.unavailable("getInputStream");
      return node.channels.input(channel);
    }

    @Override
    public Task<OutputStream> getOutputStream(Channel channel) {
      if (node.off()) return node.unavailable("getOutputStream");
      return node.channels.output(channel);
    }

    @Override
    public Task<Void> receiveFile(Channel channel, Uri uri, boolean append) {
      if (node.off()) return node.unavailable("receiveFile");
      return node.channels.receiveFile(channel, uri, append);
    }

    @Override
    public Task<Void> sendFile(Channel channel, Uri uri) {
      if (node.off()) return node.unavailable("sendFile");
      return node.channels.sendFile(channel, uri, 0, -1);
    }

    @Override
    public Task<Void> sendFile(Channel channel, Uri uri, long startOffset, long length) {
      if (node.off()) return node.unavailable("sendFile");
      return node.channels.sendFile(channel, uri, startOffset, length);
    }
  }

  // ---------------------------------------------------------------------------------------------

  static final class SimNode implements Node {
    private final String id;
    private final String name;
    private final boolean nearby;

    SimNode(String id, String name, boolean nearby) {
      this.id = id;
      this.name = name;
      this.nearby = nearby;
    }

    @Override
    public String getId() {
      return id;
    }

    @Override
    public String getDisplayName() {
      return name;
    }

    @Override
    public boolean isNearby() {
      return nearby;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof SimNode && ((SimNode) other).id.equals(id);
    }

    @Override
    public int hashCode() {
      return id.hashCode();
    }

    @Override
    public String toString() {
      return "Node{" + name + ", id=" + id + "}";
    }
  }

  static final class SimCapability implements CapabilityInfo {
    private final String name;
    private final Set<Node> nodes;

    SimCapability(String name, Set<Node> nodes) {
      this.name = name;
      this.nodes = nodes;
    }

    @Override
    public String getName() {
      return name;
    }

    @Override
    public Set<Node> getNodes() {
      return nodes;
    }
  }

  static final class SimMessage implements MessageEvent {
    private final int requestId;
    private final String path;
    private final byte[] data;
    private final String source;

    SimMessage(int requestId, String path, byte[] data, String source) {
      this.requestId = requestId;
      this.path = path;
      this.data = data;
      this.source = source;
    }

    @Override
    public int getRequestId() {
      return requestId;
    }

    @Override
    public String getPath() {
      return path;
    }

    @Override
    public byte[] getData() {
      return data;
    }

    @Override
    public String getSourceNodeId() {
      return source;
    }
  }

  /** A data item as {@code putDataItem} / {@code getDataItem} return it, already frozen. */
  static final class SimItem implements DataItem {
    private final Uri uri;
    private byte[] data;
    private final Map<String, DataItemAsset> assets = new LinkedHashMap<>();

    SimItem(DataLayer.Item item) {
      this.uri = Uri.parse(item.uri);
      this.data = item.data;
      for (Map.Entry<String, String> e : item.assets.entrySet()) {
        assets.put(e.getKey(), new SimAsset(DataLayer.playAssetId(e.getValue()), e.getKey()));
      }
    }

    @Override
    public Uri getUri() {
      return uri;
    }

    @Override
    public byte[] getData() {
      return data;
    }

    @Override
    public DataItem setData(byte[] data) {
      this.data = data;
      return this;
    }

    @Override
    public Map<String, DataItemAsset> getAssets() {
      return assets;
    }

    @Override
    public DataItem freeze() {
      return this;
    }

    @Override
    public boolean isDataValid() {
      return true;
    }
  }

  static final class SimAsset implements DataItemAsset {
    private final String id;
    private final String key;

    SimAsset(String id, String key) {
      this.id = id;
      this.key = key;
    }

    @Override
    public String getId() {
      return id;
    }

    @Override
    public String getDataItemKey() {
      return key;
    }

    @Override
    public DataItemAsset freeze() {
      return this;
    }

    @Override
    public boolean isDataValid() {
      return true;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof SimAsset && Objects.equals(((SimAsset) other).id, id);
    }

    @Override
    public int hashCode() {
      return Objects.hashCode(id);
    }
  }

  /** An asset's bytes, as a stream; there is no file descriptor behind it. */
  static final class AssetResponse extends DataClient.GetFdForAssetResponse {
    private final byte[] bytes;

    AssetResponse(byte[] bytes) {
      this.bytes = bytes;
    }

    @Override
    public ParcelFileDescriptor getFdForAsset() {
      return null;
    }

    @Override
    public InputStream getInputStream() {
      return new ByteArrayInputStream(bytes);
    }

    @Override
    public void release() {}
  }

  /**
   * Whether [api] is one of the simulator's clients on a device that has the Data Layer: a watch,
   * or a phone with a Wear OS companion app ({@link DataLayer#hasDataLayer}). On a phone without
   * one, {@code checkApiAvailability} reports the Wearable API unavailable, as on a device.
   */
  public static boolean simulated(Object api) {
    DataLayer node = nodeOf(api);
    return node != null && node.hasDataLayer();
  }

  private static DataLayer nodeOf(Object api) {
    if (api instanceof Data) return ((Data) api).node;
    if (api instanceof Messages) return ((Messages) api).node;
    if (api instanceof Nodes) return ((Nodes) api).node;
    if (api instanceof Capabilities) return ((Capabilities) api).node;
    if (api instanceof Channels) return ((Channels) api).node;
    return null;
  }

  private DataLayerClients() {}
}
