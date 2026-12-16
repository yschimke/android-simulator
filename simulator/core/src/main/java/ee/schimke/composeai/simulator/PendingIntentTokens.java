package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPendingIntent;

/**
 * {@code PendingIntent}s that cross between the device's apps and processes ({@link DeviceBus}),
 * and {@code Activity.createPendingResult}, which Robolectric leaves unimplemented.
 *
 * <p>Robolectric parcels a {@code PendingIntent} as an index into a list of its JVM's, which means
 * nothing in another app's simulator (it threw there). On a device of several apps or processes a
 * {@code PendingIntent} is parcelled instead as a token naming the app that made it and an id, and
 * one unparcelled in another app becomes a stand-in: {@code getCreatorPackage()} and {@code
 * getCreatorUid()} name that app, and every {@code send} goes back to it, which sends its own
 * {@code PendingIntent} as the system sends one on its creator's behalf: an activity started, a
 * broadcast to its receivers (those not exported among them), a service started, with the
 * sender's fill-in intent and result code. Within its own app a token comes back as the {@code
 * PendingIntent} itself.
 *
 * <p>{@code createPendingResult} gives a {@code PendingIntent} that, sent by anyone, delivers its
 * result code and data (filled into the activity's own) to the activity's {@code onActivityResult}.
 */
public final class PendingIntentTokens {

  /** Written before a token in place of Robolectric's index: "PiTk". */
  public static final int MAGIC = 0x5069546b;

  private static final String SEND = "pendingSend";
  private static final String CANCEL = "pendingCancel";

  /** The broadcast a stand-in or a pending result wraps; nothing receives it. */
  private static final String ACTION = "ee.schimke.composeai.simulator.PENDING_INTENT";

  private static volatile Application app;

  /** This app's PendingIntents the others hold, by id, and their ids. */
  private static final Map<Long, PendingIntent> exported = new ConcurrentHashMap<>();

  private static final Map<PendingIntent, Long> ids = new IdentityHashMap<>();
  private static final AtomicLong nextId = new AtomicLong(1);

  /** This JVM's life ({@link DeviceBus#LIFE}): a token from another is refused as cancelled. */
  private static final String LIFE = DeviceBus.LIFE;

  /** The stand-ins for the other apps' PendingIntents, by token, and their tokens. */
  private static final Map<String, PendingIntent> standIns = new ConcurrentHashMap<>();

  private static final Map<PendingIntent, String> tokens =
      Collections.synchronizedMap(new IdentityHashMap<>());

  /** {@code createPendingResult}'s PendingIntents, and the result each delivers. */
  private static final Map<PendingIntent, PendingResult> results =
      Collections.synchronizedMap(new IdentityHashMap<>());

  private static final AtomicInteger requestCodes = new AtomicInteger(0x5e000000);

  private PendingIntentTokens() {}

  private static final class PendingResult {
    final Activity activity;
    final Intent request;
    final int requestCode;
    final Intent data;

    PendingResult(Activity activity, Intent request, int requestCode, Intent data) {
      this.activity = activity;
      this.request = request;
      this.requestCode = requestCode;
      this.data = data;
    }
  }

  /**
   * A token's parts: the app or process that made it, that JVM's life, the id there, and whether
   * the PendingIntent is mutable (its id written with an {@code m} before it).
   */
  private static final class Token {
    final String owner;
    final String life;
    final long id;
    final boolean mutable;

    private Token(String owner, String life, long id, boolean mutable) {
      this.owner = owner;
      this.life = life;
      this.id = id;
      this.mutable = mutable;
    }

    static Token parse(String token) {
      int last = token.lastIndexOf('\u0001');
      int middle = token.lastIndexOf('\u0001', last - 1);
      String id = token.substring(last + 1);
      boolean mutable = id.startsWith("m");
      return new Token(
          token.substring(0, middle),
          token.substring(middle + 1, last),
          Long.parseLong(mutable ? id.substring(1) : id),
          mutable);
    }
  }

  /** Answers the other apps' sends of this app's PendingIntents. */
  static void serve(Application application) {
    app = application;
    // Answered on a binder thread: the sender waits for it, and this app's main thread may itself
    // be waiting on the sender (a startService whose onStartCommand sends it).
    DeviceBus.onBinderThread(
        SEND,
        (from, body, reply) -> {
          PendingIntent pending =
              LIFE.equals(body.optString("life")) ? exported.get(body.getLong("id")) : null;
          // Cancelled by this app since it was handed over, or a one-shot one already sent: the
          // sender's send() throws. Checked and consumed at once, so two sends of a one-shot
          // PendingIntent racing each other run it once.
          boolean accepted = false;
          if (pending != null) {
            ShadowPendingIntent shadow = Shadow.extract(pending);
            synchronized (shadow) {
              if (!shadow.isCanceled()) {
                accepted = true;
                if ((shadow.getFlags() & PendingIntent.FLAG_ONE_SHOT) != 0) pending.cancel();
              }
            }
          }
          if (!accepted) {
            reply.send(new Protocol.Json().put("canceled", true).object());
            return;
          }
          Intent fillIn = AndroidValues.intent(body, "fillIn");
          sendHere(
              pending, body.optInt("code"), fillIn, Protocol.string(body, "permission"));
          reply.send(new JSONObject());
        },
        (from, body) -> null);
    // Another of this app's processes cancelled one of its PendingIntents made here.
    DeviceBus.onBinderThread(
        CANCEL,
        (from, body, reply) -> {
          PendingIntent pending =
              LIFE.equals(body.optString("life")) ? exported.get(body.getLong("id")) : null;
          if (pending != null) {
            ShadowPendingIntent shadow = Shadow.extract(pending);
            synchronized (shadow) {
              pending.cancel();
            }
          }
          reply.send(new JSONObject());
        },
        (from, body) -> null);
  }

  /**
   * {@code cancel()} of [pending]: true when this handled it, a stand-in for another app's, which
   * is not this app's to cancel, so it stays as it is. A stand-in for one of this app's own,
   * made in another of its processes, is cancelled there too, for every holder, and false is
   * returned so it is cancelled here as well.
   */
  public static boolean cancel(PendingIntent pending) {
    String token = tokens.get(pending);
    if (token == null) return false;
    Token parsed = Token.parse(token);
    Application context = app;
    String own = context == null ? null : context.getPackageName();
    if (own == null || !own.equals(AppProcesses.packageOf(parsed.owner))) {
      System.err.println("PendingIntent: " + own + " may not cancel " + parsed.owner + "'s");
      return true;
    }
    DeviceBus.request(
        parsed.owner,
        CANCEL,
        new Protocol.Json().put("id", parsed.id).put("life", parsed.life).object());
    return false;
  }

  /**
   * Whether a send of [pending] is this class's: a stand-in for another app's or process's
   * PendingIntent, or a {@code createPendingResult} one.
   */
  static boolean owns(PendingIntent pending) {
    return tokens.containsKey(pending) || results.containsKey(pending);
  }

  /** Whether PendingIntents are parcelled as tokens: on a device of several apps or processes. */
  public static boolean tokenize() {
    return DeviceBus.enabled();
  }

  /** Writes [pending] as a token. */
  public static void write(PendingIntent pending, Parcel out) {
    out.writeInt(MAGIC);
    out.writeString(tokenOf(pending));
  }

  private static String tokenOf(PendingIntent pending) {
    String standIn = tokens.get(pending);
    if (standIn != null) return standIn;
    long id;
    synchronized (ids) {
      Long known = ids.get(pending);
      if (known == null) {
        known = nextId.getAndIncrement();
        ids.put(pending, known);
        exported.put(known, pending);
      }
      id = known;
    }
    ShadowPendingIntent shadow = Shadow.extract(pending);
    // Its mutability, which the holder sees (isImmutable(), a fill-in the system drops or keeps).
    String mutable = shadow.isImmutable() ? "" : "m";
    return DeviceBus.address() + "\u0001" + LIFE + "\u0001" + mutable + id;
  }

  /**
   * [pending] as {@code sim-sysui/1} names a PendingIntent: its token's parts, {@code {owner, life,
   * id, mutable}}, which the world sends back to its owner as the token itself.
   */
  static JSONObject reference(PendingIntent pending) {
    Token token = Token.parse(tokenOf(pending));
    return new Protocol.Json()
        .put("owner", token.owner)
        .put("life", token.life)
        .put("id", token.id)
        .put("mutable", token.mutable)
        .object();
  }

  /**
   * For a stand-in for another app's PendingIntent: its owner's bus address, its id there and that
   * JVM's life, as {@code {owner, id, life}}; null for one of this app's own.
   */
  public static String[] parts(PendingIntent pending) {
    String token = tokens.get(pending);
    if (token == null) return null;
    Token parsed = Token.parse(token);
    return new String[] {parsed.owner, Long.toString(parsed.id), parsed.life};
  }

  /**
   * The intent this app's PendingIntent [id] (handed to another app in this JVM's [life]) starts,
   * a copy; null when it is gone or was cancelled.
   */
  public static Intent savedIntent(long id, String life) {
    if (!LIFE.equals(life)) return null;
    PendingIntent pending = exported.get(id);
    if (pending == null) return null;
    ShadowPendingIntent shadow = Shadow.extract(pending);
    if (shadow.isCanceled() || shadow.getSavedIntent() == null) return null;
    return new Intent(shadow.getSavedIntent());
  }

  /** The PendingIntent [token] names: this app's own, or a stand-in for another's. */
  public static PendingIntent read(String token) {
    Token parsed = Token.parse(token);
    String owner = parsed.owner;
    long id = parsed.id;
    if (owner.equals(DeviceBus.address()) && LIFE.equals(parsed.life)) {
      PendingIntent own = exported.get(id);
      if (own != null) return own;
    }
    return standIns.computeIfAbsent(token, t -> standIn(t, owner, parsed.mutable));
  }

  private static PendingIntent standIn(String token, String owner, boolean mutable) {
    // Before Session serves (a provider's answer to Application.onCreate): the app itself.
    Application context = app != null ? app : org.robolectric.RuntimeEnvironment.getApplication();
    if (context == null) throw new IllegalStateException("no app to hold " + token);
    PendingIntent pending =
        PendingIntent.getBroadcast(
            context,
            requestCodes.getAndIncrement(),
            new Intent(ACTION).setPackage(context.getPackageName()).putExtra("token", token),
            // As mutable as the PendingIntent it stands for: its holder reads isImmutable().
            mutable ? PendingIntent.FLAG_MUTABLE : PendingIntent.FLAG_IMMUTABLE);
    ShadowPendingIntent shadow = Shadow.extract(pending);
    String creator = AppProcesses.packageOf(owner);
    shadow.setCreatorPackage(creator);
    shadow.setCreatorUid(DevicePeers.uidOf(context, creator));
    tokens.put(pending, token);
    return pending;
  }

  /** {@code Activity.createPendingResult}: a PendingIntent that delivers [activity]'s result. */
  public static PendingIntent createPendingResult(
      Activity activity, int requestCode, Intent data, int flags) {
    PendingIntent pending =
        PendingIntent.getBroadcast(
            activity.getApplicationContext(),
            requestCodes.getAndIncrement(),
            new Intent(ACTION).setPackage(activity.getPackageName()),
            // A one-shot result is sent once; the data it delivers is the activity's own.
            (flags & PendingIntent.FLAG_ONE_SHOT) | PendingIntent.FLAG_IMMUTABLE);
    Navigator navigator = Navigator.current();
    results.put(
        pending,
        new PendingResult(
            activity,
            navigator == null ? null : navigator.requestOf(activity),
            requestCode,
            data == null ? null : new Intent(data)));
    return pending;
  }

  /**
   * A {@code send} of [pending], which this handles when it is another app's stand-in or a pending
   * result: true when it did, false to let Robolectric send it.
   */
  public static boolean send(PendingIntent pending, int code, Intent fillIn)
      throws PendingIntent.CanceledException {
    return send(pending, code, fillIn, null, null);
  }

  /**
   * As {@link #send(PendingIntent, int, Intent)}, telling [onFinished] once the send is done, on
   * [handler] (a binder thread when null), as the system does.
   */
  public static boolean send(
      PendingIntent pending,
      int code,
      Intent fillIn,
      PendingIntent.OnFinished onFinished,
      Handler handler)
      throws PendingIntent.CanceledException {
    return send(pending, code, fillIn, onFinished, handler, null);
  }

  /**
   * As {@link #send(PendingIntent, int, Intent, PendingIntent.OnFinished, Handler)}; a broadcast
   * reaches only the receivers that hold [requiredPermission], when it is not null.
   */
  public static boolean send(
      PendingIntent pending,
      int code,
      Intent fillIn,
      PendingIntent.OnFinished onFinished,
      Handler handler,
      String requiredPermission)
      throws PendingIntent.CanceledException {
    boolean handled = sendWithoutCallback(pending, code, fillIn, requiredPermission);
    if (handled && onFinished != null) {
      Intent sent = fillIn == null ? new Intent() : new Intent(fillIn);
      Runnable finish = () -> onFinished.onSendFinished(pending, sent, code, null, null);
      if (handler != null) {
        handler.post(finish);
      } else {
        Thread thread = new Thread(finish, "PendingIntent-finished");
        thread.setDaemon(true);
        thread.start();
      }
    }
    return handled;
  }

  private static boolean sendWithoutCallback(
      PendingIntent pending, int code, Intent fillIn, String requiredPermission)
      throws PendingIntent.CanceledException {
    String token = tokens.get(pending);
    if (token != null) {
      Token parsed = Token.parse(token);
      String owner = parsed.owner;
      // Cancelled here (one of this app's own, cancelled from this process): not sent.
      ShadowPendingIntent standIn = Shadow.extract(pending);
      if (standIn.isCanceled()) throw new PendingIntent.CanceledException("cancelled: " + pending);
      JSONObject answer;
      try {
        // The creating app answers at once, before it sends: whether it still holds the intent.
        // One still starting (on the bus before it serves) is waited for first.
        DeviceBus.awaitRunning(owner);
        answer =
            DeviceBus.request(
                    owner,
                    SEND,
                    new Protocol.Json()
                        .put("id", parsed.id)
                        .put("life", parsed.life)
                        .put("code", code)
                        .put("fillIn", AndroidValues.intentOrNull(fillIn))
                        .put("permission", requiredPermission)
                        .object())
                .get(10, java.util.concurrent.TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new PendingIntent.CanceledException(e);
      } catch (java.util.concurrent.ExecutionException
          | java.util.concurrent.TimeoutException e) {
        // The app that made it is gone: as a device's, its PendingIntent is dead.
        throw new PendingIntent.CanceledException(e);
      }
      if (answer.optBoolean("canceled")) {
        throw new PendingIntent.CanceledException(owner + " cancelled " + pending);
      }
      return true;
    }
    if (results.containsKey(pending)) {
      // Cancelled, or a one-shot one already sent: as any PendingIntent, it is not sent.
      ShadowPendingIntent shadow = Shadow.extract(pending);
      synchronized (shadow) {
        if (shadow.isCanceled()) {
          throw new PendingIntent.CanceledException("cancelled: " + pending);
        }
        if ((shadow.getFlags() & PendingIntent.FLAG_ONE_SHOT) != 0) pending.cancel();
      }
      sendHere(pending, code, fillIn, null);
      return true;
    }
    return false;
  }

  /**
   * Sends [pending], this app's own, as the system does on its behalf; a broadcast only to the
   * receivers that hold [requiredPermission], when it is not null.
   */
  private static void sendHere(
      PendingIntent pending, int code, Intent fillIn, String requiredPermission) {
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              Navigator navigator = Navigator.current();
              PendingResult result = results.get(pending);
              if (result != null) {
                if (navigator == null) return;
                Activity requester =
                    navigator.isRunning(result.activity)
                        ? result.activity
                        : result.request == null ? null : navigator.runningFor(result.request);
                if (requester == null) return;
                Intent data = result.data == null ? fillIn : new Intent(result.data);
                if (result.data != null && fillIn != null) data.fillIn(fillIn, 0);
                navigator.deliverResult(requester, result.requestCode, code, data);
                return;
              }
              try {
                ShadowPendingIntent shadow = Shadow.extract(pending);
                if (shadow.isService() || shadow.isForegroundService()) {
                  // Through the app's own startService, which runs a service of another of its
                  // processes there (DeviceServices).
                  Intent start = new Intent(shadow.getSavedIntent());
                  if (fillIn != null && !shadow.isImmutable()) start.fillIn(fillIn, 0);
                  if (shadow.isForegroundService()) app.startForegroundService(start);
                  else app.startService(start);
                } else if (shadow.isBroadcast()) {
                  // Through the app's own sendBroadcast, as the system sends it on the app's
                  // behalf: to a receiver in another of its processes there, and with a receiver
                  // permission only to the receivers, here and in the other apps, that hold it.
                  Intent broadcast = new Intent(shadow.getSavedIntent());
                  if (fillIn != null && !shadow.isImmutable()) broadcast.fillIn(fillIn, 0);
                  if (requiredPermission != null) app.sendBroadcast(broadcast, requiredPermission);
                  else app.sendBroadcast(broadcast);
                } else if (navigator != null) {
                  PendingIntents.send(pending, fillIn, navigator, true);
                } else {
                  pending.send(app, code, fillIn);
                }
              } catch (RuntimeException | PendingIntent.CanceledException e) {
                System.err.println("PendingIntent: cannot send " + pending + ": " + e);
              }
            });
  }
}
