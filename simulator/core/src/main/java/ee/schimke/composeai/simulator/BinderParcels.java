package ee.schimke.composeai.simulator;

import android.app.Application;
import android.os.Binder;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.Base64;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.res.android.NativeObjRegistry;
import org.robolectric.shadows.ShadowParcel;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Binder objects inside a {@link Parcel} that crosses between the device's apps ({@link
 * DeviceBus}): an AIDL callback passed as an argument, a {@code Messenger}'s {@code replyTo}, an
 * interface a method returns, a {@code Messenger} in an intent's extras. On a device the binder
 * driver hands the receiving process a proxy whose calls reach the object in the sending process;
 * here likewise:
 *
 * <ul>
 *   <li>as a parcel is marshalled, each binder in it is exported under an id and written as a token
 *       naming this app and that id;
 *   <li>as one is unmarshalled, each token becomes a {@link Peer}, a binder whose {@code transact}
 *       goes over the bus to the app that exported the object, which runs it there with the
 *       caller's uid ({@code Binder.getCallingUid()}), its own parcels crossing the same way. A
 *       token of this app's own comes back as the object itself.
 * </ul>
 *
 * The owning app runs those calls on a binder thread, not its main thread, as a device does, so a
 * callback made while the caller waits on its own call does not deadlock. A {@code FLAG_ONEWAY}
 * call does not wait for its answer, and a binder's oneway calls run in the order they were made.
 * One binder is one {@link Peer} in each app, so a callback
 * registered and later unregistered is recognised ({@code RemoteCallbackList}). A peer whose app
 * has gone fails its calls with {@link DeadObjectException}.
 *
 * <p>Robolectric's {@link Parcel} keeps each value as an item, and cannot marshall a binder one;
 * the tokens replace those items while the parcel is marshalled, and replace the tokens again once
 * one is unmarshalled. A {@code ParcelFileDescriptor} crosses as its file's path ({@code
 * SimulatorShadowParcelFileDescriptor}).
 */
final class BinderParcels {

  static final String TRANSACT = "binderTransact";
  private static final long TIMEOUT_S = 10;
  private static final String TOKEN = "\u0001composeai-binder\u0001";

  private static volatile Application app;

  /** This app's binders the other apps hold, by id, and their ids. */
  private static final Map<Long, IBinder> exported = new ConcurrentHashMap<>();

  private static final Map<IBinder, Long> ids = new IdentityHashMap<>();
  private static final AtomicLong nextId = new AtomicLong(1);

  /** The other apps' binders this app holds, by token. */
  private static final Map<String, Peer> peers = new ConcurrentHashMap<>();

  private BinderParcels() {}

  /** Runs the other apps' calls into this app's binders. */
  static void serve(Application application) {
    app = application;
    DeviceBus.onGone(BinderParcels::gone);
    DeviceBus.onBinderThread(
        TRANSACT,
        (from, body, reply) -> {
          // A token from this address's earlier life names nothing here: that binder died with it.
          IBinder binder =
              DeviceBus.LIFE.equals(body.optString("life"))
                  ? exported.get(body.getLong("binder"))
                  : null;
          if (binder == null) {
            reply.fail(BusError.gone("no binder " + body.getLong("binder")));
            return;
          }
          reply.send(run(binder, from, body));
        },
        // A binder's oneway calls run one at a time, in order, as the binder driver serialises
        // them; its other calls, and other binders', run concurrently.
        (from, body) ->
            (body.optInt("flags") & IBinder.FLAG_ONEWAY) != 0
                ? orderOf(body.optLong("binder"))
                : null);
  }

  /**
   * What orders a oneway call into this app's exported binder [id]: the binder itself, which a
   * bound service's calls share ({@code DeviceServices}).
   */
  private static Object orderOf(long id) {
    IBinder binder = exported.get(id);
    return binder != null ? binder : "oneway:" + id;
  }

  /**
   * Runs one call another node made into [binder], its parcel read from [body] ({@link #read}): the
   * answer's {@code handled} and reply parcel ({@link #put}).
   */
  static JSONObject run(IBinder binder, String from, JSONObject body) throws Exception {
    Parcel data = Parcel.obtain();
    Parcel out = Parcel.obtain();
    try {
      read(data, body);
      int flags = body.optInt("flags");
      boolean handled =
          app == null
              ? binder.transact(body.getInt("code"), data, out, flags)
              : DevicePeers.asCaller(
                  app, from, () -> binder.transact(body.getInt("code"), data, out, flags));
      Protocol.Json answer = new Protocol.Json().put("handled", handled);
      put(answer, out, from);
      return answer.object();
    } finally {
      data.recycle();
      out.recycle();
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Parcels

  /**
   * Puts [parcel] into [json], a call or its answer to [to]: as {@code binder-wire/1}'s typed items
   * ({@code items}), which every node reads; or, holding a value items have no form for, as
   * Robolectric's marshalled bytes ({@code jser}), when [to] said it speaks them.
   */
  static void put(Protocol.Json json, Parcel parcel, String to) {
    try {
      json.put("items", ParcelItems.encode(parcel));
    } catch (IllegalArgumentException e) {
      if (!DeviceBus.speaks(to, DeviceBus.PARCEL_JSER)) throw e;
      json.put("jser", Base64.getEncoder().encodeToString(marshall(parcel)));
    }
  }

  /** Reads into [parcel] the one [json] carries ({@link #put}), and rewinds it. */
  static void read(Parcel parcel, JSONObject json) throws JSONException {
    if (json.has("items")) {
      ParcelItems.decode(parcel, json.getJSONArray("items"));
    } else {
      unmarshall(parcel, Base64.getDecoder().decode(json.getString("jser")));
    }
  }

  /**
   * [parcel]'s bytes, as {@link Parcel#marshall()} gives them, with each binder in it exported and
   * written as a token. The parcel itself is left as it was.
   */
  static byte[] marshall(Parcel parcel) {
    Object[] items = items(parcel);
    if (items == null) return parcel.marshall();
    Object[] original = items.clone();
    try {
      replace(
          items,
          value -> value instanceof IBinder ? token((IBinder) value) : null);
      return parcel.marshall();
    } finally {
      System.arraycopy(original, 0, items, 0, items.length);
    }
  }

  /**
   * Replaces in [items] each item whose value [swap] gives a replacement for, at every position
   * it takes: Robolectric's parcel holds an item at each of the byte positions it spans.
   */
  private static void replace(Object[] items, java.util.function.Function<Object, Object> swap) {
    Map<Object, Object> done = new IdentityHashMap<>();
    for (int i = 0; i < items.length; i++) {
      Object item = items[i];
      if (item == null) continue;
      Object swapped = done.get(item);
      if (swapped == null && !done.containsKey(item)) {
        Object replacement = swap.apply(ReflectionHelpers.getField(item, "value"));
        swapped =
            replacement == null
                ? null
                : item(ReflectionHelpers.getField(item, "sizeBytes"), replacement);
        done.put(item, swapped);
      }
      if (swapped != null) items[i] = swapped;
    }
  }

  /** {@link Parcel#unmarshall}, each token in [bytes] becoming the binder it names. */
  static void unmarshall(Parcel parcel, byte[] bytes) {
    parcel.unmarshall(bytes, 0, bytes.length);
    parcel.setDataPosition(0);
    Object[] items = items(parcel);
    if (items == null) return;
    replace(
        items,
        value ->
            value instanceof String && ((String) value).startsWith(TOKEN)
                ? binder((String) value)
                : null);
  }

  /** Robolectric's items of [parcel], live; null when its parcel is not the one that has them. */
  static Object[] items(Parcel parcel) {
    try {
      return ReflectionHelpers.getField(buffer(parcel), "data");
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** The {@code ShadowParcel.ByteBuffer} that holds [parcel]'s items. */
  static Object buffer(Parcel parcel) {
    long pointer = ReflectionHelpers.getField(parcel, "mNativePtr");
    NativeObjRegistry<?> registry =
        ReflectionHelpers.getStaticField(ShadowParcel.class, "NATIVE_BYTE_BUFFER_REGISTRY");
    return registry.getNativeObject(pointer);
  }

  private static Object item(int sizeBytes, Object value) {
    try {
      return ReflectionHelpers.callConstructor(
          Class.forName(
              "org.robolectric.shadows.ShadowParcel$ByteBuffer$FakeEncodedItem",
              false,
              ShadowParcel.class.getClassLoader()),
          ClassParameter.from(int.class, sizeBytes),
          ClassParameter.from(Object.class, value));
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Tokens

  /** [binder], exported for the other apps: the token a parcel carries it as. */
  static String export(IBinder binder) {
    return token(binder);
  }

  /**
   * [binder], exported for the other nodes on the bus, as {@link ParcelItems} carries it: the
   * {@code owner} that holds the object, that owner's {@code life} and the object's {@code id}.
   */
  static JSONObject ref(IBinder binder) {
    String rest = token(binder).substring(TOKEN.length());
    int last = rest.lastIndexOf('\u0001');
    int middle = rest.lastIndexOf('\u0001', last - 1);
    return new Protocol.Json()
        .put("owner", rest.substring(0, middle))
        .put("life", rest.substring(middle + 1, last))
        .put("id", Long.parseLong(rest.substring(last + 1)))
        .object();
  }

  /** The binder [ref] names ({@link #ref}): this app's own object, or a proxy of another node's. */
  static IBinder binder(JSONObject ref) {
    return binder(
        TOKEN
            + ref.optString("owner")
            + "\u0001"
            + ref.optString("life")
            + "\u0001"
            + ref.optLong("id"));
  }

  private static String token(IBinder binder) {
    if (binder instanceof Peer) return ((Peer) binder).token;
    // Another app's service binder, passed on: the service's own, so calls reach it directly.
    if (binder instanceof DeviceServices.Remote && ((DeviceServices.Remote) binder).token != null) {
      return ((DeviceServices.Remote) binder).token;
    }
    long id;
    synchronized (ids) {
      Long known = ids.get(binder);
      if (known == null) {
        known = nextId.getAndIncrement();
        ids.put(binder, known);
        exported.put(known, binder);
      }
      id = known;
    }
    return TOKEN + DeviceBus.address() + "\u0001" + DeviceBus.LIFE + "\u0001" + id;
  }

  /** The lives of the apps and processes that died: their tokens name dead binders from now on. */
  private static final java.util.Set<String> deadLives = ConcurrentHashMap.newKeySet();

  private static IBinder binder(String token) {
    String rest = token.substring(TOKEN.length());
    int last = rest.lastIndexOf('\u0001');
    int middle = rest.lastIndexOf('\u0001', last - 1);
    String owner = rest.substring(0, middle);
    String life = rest.substring(middle + 1, last);
    long id = Long.parseLong(rest.substring(last + 1));
    if (owner.equals(DeviceBus.address()) && life.equals(DeviceBus.LIFE)) {
      IBinder own = exported.get(id);
      if (own != null) return own;
    }
    return peers.computeIfAbsent(
        token,
        t -> {
          Peer peer = new Peer(t, owner, life, id);
          // One of a process that died since: dead as it is reparcelled, not a call into whatever
          // its restarted process exported under the same id.
          if (deadLives.contains(owner + "\u0001" + life)) peer.dead = true;
          return peer;
        });
  }

  /**
   * [gone], an app or process whose JVM ended: the binders of its this app holds die, their {@code
   * linkToDeath} recipients hearing {@code binderDied}, and the next token of it is a new proxy.
   */
  private static void gone(String gone) {
    for (Peer peer : new java.util.ArrayList<>(peers.values())) {
      if (!peer.owner.equals(gone)) continue;
      deadLives.add(peer.owner + "\u0001" + peer.life);
      peers.remove(peer.token);
      peer.dead = true;
      died(peer);
    }
  }

  /** Tells [binder]'s {@code linkToDeath} recipients that it died, on a binder thread. */
  static void died(Binder binder) {
    org.robolectric.shadows.ShadowBinder shadow = org.robolectric.shadow.api.Shadow.extract(binder);
    for (IBinder.DeathRecipient recipient : shadow.getDeathRecipients()) {
      Thread thread =
          new Thread(
              () -> {
                try {
                  recipient.binderDied(binder);
                } catch (RuntimeException e) {
                  System.err.println("binderDied: " + e);
                }
              },
              "binder-died");
      thread.setDaemon(true);
      thread.start();
    }
  }

  /** Another app's binder, as this app holds it. */
  static final class Peer extends Binder {
    final String token;
    private final String owner;
    private final String life;
    private final long id;

    /** Set when its app or process died ({@link #gone}). */
    volatile boolean dead;

    Peer(String token, String owner, String life, long id) {
      this.token = token;
      this.owner = owner;
      this.life = life;
      this.id = id;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
        throws RemoteException {
      if (dead) throw new DeadObjectException(owner + " died");
      Protocol.Json request =
          new Protocol.Json()
              .put("binder", id)
              .put("life", life)
              .put("code", code)
              .put("flags", flags);
      put(request, data, owner);
      java.util.concurrent.CompletableFuture<JSONObject> answer =
          DeviceBus.request(owner, TRANSACT, request.object());
      if ((flags & IBinder.FLAG_ONEWAY) != 0) return true;
      return answered(owner, answer, reply);
    }

    @Override
    public boolean isBinderAlive() {
      return !dead && DeviceBus.isRunning(owner);
    }

    @Override
    public boolean pingBinder() {
      return isBinderAlive();
    }

    @Override
    public String toString() {
      return "BinderProxy{" + owner + "#" + id + "}";
    }
  }

  /** Waits for [answer] and writes its reply into [reply]: whether the call was handled. */
  static boolean answered(
      String owner, java.util.concurrent.Future<JSONObject> answer, Parcel reply)
      throws RemoteException {
    JSONObject body;
    try {
      body = answer.get(TIMEOUT_S, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new DeadObjectException(e.toString());
    } catch (ExecutionException e) {
      throw new DeadObjectException(BusError.of(e).getMessage());
    } catch (TimeoutException e) {
      throw new DeadObjectException(owner + " did not answer: " + e);
    }
    if (reply != null && (body.has("items") || body.has("jser"))) {
      try {
        read(reply, body);
      } catch (JSONException e) {
        throw new DeadObjectException(owner + " answered with a bad parcel: " + e);
      }
    }
    return body.optBoolean("handled", true);
  }
}
