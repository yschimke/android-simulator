package ee.schimke.composeai.simulator.apksim.facepush.slots;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.OutcomeReceiver;
import android.os.ParcelFileDescriptor;
import com.google.wear.services.watchfaces.watchfacepush.ListWatchFaceSlotsResponse;
import com.google.wear.services.watchfaces.watchfacepush.WatchFacePushManager.AddException;
import com.google.wear.services.watchfaces.watchfacepush.WatchFacePushManager.IsActiveException;
import com.google.wear.services.watchfaces.watchfacepush.WatchFacePushManager.ListException;
import com.google.wear.services.watchfaces.watchfacepush.WatchFacePushManager.RemoveException;
import com.google.wear.services.watchfaces.watchfacepush.WatchFacePushManager.SetActiveException;
import com.google.wear.services.watchfaces.watchfacepush.WatchFacePushManager.UpdateException;
import com.google.wear.services.watchfaces.watchfacepush.WatchFaceSlot;
import dev.apksim.plugin.PluginContext;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The watch's side of Watch Face Push: the faces the app has installed, and which one it made the
 * watch's. One is shown by apksim's own {@code watchface show}, so whatever runtime for the Watch
 * Face Format is there draws it.
 *
 * <p>Requests are done one after another on a thread of their own, as another process would, and
 * answered on the executor the app gave.
 */
public final class PushedFaces {
  private static final String STARTING = "the app is still starting";
  private static final String FORMAT = "com.google.wear.watchface.format.version";

  /** An installed face, its APK, and what the simulator's player was given for it, or null. */
  private static final class Pushed {
    final WatchFaceSlot slot;
    final Path apk;
    final Path compiled;

    Pushed(WatchFaceSlot slot, Path apk, Path compiled) {
      this.slot = slot;
      this.apk = apk;
      this.compiled = compiled;
    }
  }

  /** Why a face is refused; add and update have a code of their own for each. */
  private enum Refusal {
    TOKEN,
    CONTENT,
    CODE,
    NAME
  }

  private static final class Refused extends Exception {
    final Refusal why;

    Refused(Refusal why) {
      super(why.name(), null, false, false);
      this.why = why;
    }
  }

  private interface Request<R> {
    R run() throws Exception;
  }

  /** One for the run: an app may keep the manager in a static from one test to the next. */
  public static final PushedFaces ONLY = new PushedFaces();

  private volatile PluginContext context;
  private volatile int limit;
  private volatile boolean rejects;
  private final FaceCompiler compiler = new FaceCompiler();
  private final ExecutorService requests =
      Executors.newSingleThreadExecutor(
          run -> {
            Thread thread = new Thread(run, "apksim-watch-face-push");
            thread.setDaemon(true);
            return thread;
          });

  /** Guarded by this, as {@link #describe} reads it on the main thread. */
  private final Map<String, Pushed> slots = new LinkedHashMap<>();

  private String active;
  private boolean activated;
  private int last;
  private Path folder;

  private PushedFaces() {}

  /** For the application of {@code context}: a test run has a new one for each test. */
  public void install(PluginContext context) {
    this.context = context;
    Map<String, String> options = context.options();
    limit = Integer.parseInt(options.getOrDefault("slots", "1"));
    rejects = "reject".equals(options.get("token"));
  }

  public void list(
      Executor executor, OutcomeReceiver<ListWatchFaceSlotsResponse, ListException> receiver) {
    ask(
        executor,
        receiver,
        ListException.class,
        ListException::new,
        () -> {
          synchronized (this) {
            List<WatchFaceSlot> installed = new ArrayList<>();
            for (Pushed pushed : slots.values()) installed.add(pushed.slot);
            return new ListWatchFaceSlotsResponse(
                installed, Math.max(0, limit - installed.size()));
          }
        });
  }

  public void add(
      String client,
      ParcelFileDescriptor apk,
      String token,
      Executor executor,
      OutcomeReceiver<WatchFaceSlot, AddException> receiver) {
    ParcelFileDescriptor sent = received(apk);
    ask(
        executor,
        receiver,
        AddException.class,
        AddException::new,
        () -> {
          Path file = copy(sent);
          try {
            checkToken(token);
            String id;
            synchronized (this) {
              if (slots.size() >= limit) {
                throw new AddException(AddException.ADD_SLOT_LIMIT_REACHED_ERROR);
              }
              id = "slot-" + (last + 1);
            }
            Pushed pushed = install(client, id, file);
            synchronized (this) {
              last++;
              slots.put(id, pushed);
            }
            return pushed.slot;
          } catch (Refused e) {
            delete(file);
            switch (e.why) {
              case TOKEN:
                throw new AddException(AddException.ADD_INVALID_VALIDATION_TOKEN_ERROR);
              case CODE:
                throw new AddException(AddException.ADD_SECURITY_ERROR);
              case NAME:
                throw new AddException(AddException.ADD_INVALID_PACKAGE_NAME_ERROR);
              default:
                throw new AddException(AddException.ADD_INVALID_CONTENT_ERROR);
            }
          } catch (AddException e) {
            delete(file);
            throw e;
          }
        });
  }

  public void update(
      String client,
      String id,
      ParcelFileDescriptor apk,
      String token,
      Executor executor,
      OutcomeReceiver<WatchFaceSlot, UpdateException> receiver) {
    ParcelFileDescriptor sent = received(apk);
    ask(
        executor,
        receiver,
        UpdateException.class,
        UpdateException::new,
        () -> {
          Path file = copy(sent);
          try {
            Pushed before = pushed(id);
            if (before == null) {
              throw new UpdateException(UpdateException.UPDATE_INVALID_SLOT_ID_ERROR);
            }
            checkToken(token);
            Pushed pushed = install(client, id, file);
            // The wearer may have picked another face since, or this one without the app.
            String face = face();
            boolean shown;
            synchronized (this) {
              shown =
                  face == null ? id.equals(active) : face.equals(before.slot.getPackageName());
              slots.put(id, pushed);
            }
            forget(before);
            if (shown) show(pushed);
            return pushed.slot;
          } catch (Refused e) {
            delete(file);
            switch (e.why) {
              case TOKEN:
                throw new UpdateException(UpdateException.UPDATE_INVALID_VALIDATION_TOKEN_ERROR);
              case CODE:
                throw new UpdateException(UpdateException.UPDATE_SECURITY_ERROR);
              case NAME:
                throw new UpdateException(UpdateException.UPDATE_INVALID_PACKAGE_NAME_ERROR);
              default:
                throw new UpdateException(UpdateException.UPDATE_INVALID_CONTENT_ERROR);
            }
          } catch (UpdateException e) {
            delete(file);
            throw e;
          }
        });
  }

  public void remove(
      String id, Executor executor, OutcomeReceiver<Void, RemoveException> receiver) {
    ask(
        executor,
        receiver,
        RemoveException.class,
        RemoveException::new,
        () -> {
          Pushed gone;
          synchronized (this) {
            gone = slots.remove(id);
            if (id != null && id.equals(active)) active = null;
          }
          if (gone == null) throw new RemoveException(RemoveException.REMOVE_INVALID_SLOT_ID_ERROR);
          String name = gone.slot.getPackageName();
          onMain(
              () -> {
                if (name.equals(shownFace())) context.command("watchface", "remove");
              });
          forget(gone);
          return null;
        });
  }

  public void setActive(
      String id, Executor executor, OutcomeReceiver<Void, SetActiveException> receiver) {
    ask(
        executor,
        receiver,
        SetActiveException.class,
        SetActiveException::new,
        () -> {
          Pushed pushed = pushed(id);
          if (pushed == null) {
            throw new SetActiveException(SetActiveException.SET_ACTIVE_INVALID_SLOT_ID_ERROR);
          }
          synchronized (this) {
            // A watch lets an app do this once, and leaves it to the wearer after that.
            if (activated) {
              throw new SetActiveException(
                  SetActiveException.SET_ACTIVE_MAXIMUM_ATTEMPTS_REACHED_ERROR);
            }
            activated = true;
            active = id;
          }
          show(pushed);
          return null;
        });
  }

  public void isActive(
      String client,
      String packageName,
      Executor executor,
      OutcomeReceiver<Boolean, IsActiveException> receiver) {
    ask(
        executor,
        receiver,
        IsActiveException.class,
        IsActiveException::new,
        () -> {
          if (!named(client, packageName)) {
            throw new IsActiveException(IsActiveException.IS_ACTIVE_FORBIDDEN_ERROR);
          }
          String shown = face();
          synchronized (this) {
            boolean installed = false;
            for (Pushed pushed : slots.values()) {
              installed |= pushed.slot.getPackageName().equals(packageName);
            }
            // With none on the screen it is the one the app chose: nothing may be there to draw it,
            // or the wearer has gone back to the app.
            Pushed chosen = active == null ? null : slots.get(active);
            String face = shown != null || chosen == null ? shown : chosen.slot.getPackageName();
            return installed && packageName.equals(face);
          }
        });
  }

  /** The {@code facepush} command: {@code 1 of 1: slot-1 PACKAGE 3 active}. */
  public synchronized String describe() {
    StringBuilder all = new StringBuilder().append(slots.size()).append(" of ").append(limit);
    for (Pushed pushed : slots.values()) {
      WatchFaceSlot slot = pushed.slot;
      all.append(all.indexOf(":") < 0 ? ": " : "; ")
          .append(slot.getSlotId())
          .append(' ')
          .append(slot.getPackageName())
          .append(' ')
          .append(slot.getVersionCode());
      if (slot.getSlotId().equals(active)) all.append(" active");
    }
    return all.toString();
  }

  /** A watch without pushed faces, for the next test. */
  public void reset() {
    List<Pushed> all;
    synchronized (this) {
      all = new ArrayList<>(slots.values());
      slots.clear();
      active = null;
      activated = false;
      last = 0;
    }
    all.forEach(this::forget);
  }

  private <R, E extends RuntimeException> void ask(
      Executor executor,
      OutcomeReceiver<R, E> receiver,
      Class<E> known,
      Function<Throwable, E> unknown,
      Request<R> request) {
    requests.execute(
        () -> {
          R result;
          try {
            result = request.run();
          } catch (Throwable e) {
            E error = known.isInstance(e) ? known.cast(e) : unknown.apply(e);
            if (error != e) System.err.println("[facepush] " + e);
            executor.execute(() -> receiver.onError(error));
            return;
          }
          executor.execute(() -> receiver.onResult(result));
        });
  }

  private synchronized Pushed pushed(String id) {
    return slots.get(id);
  }

  private void checkToken(String token) throws Refused {
    // A real token is a signature over the APK, which only the watch can check. One that says it
    // is invalid is refused, as in the simulator, for an app's test of that.
    if (rejects
        || token == null
        || token.isBlank()
        || token.trim().toLowerCase(Locale.ROOT).startsWith("invalid")) {
      throw new Refused(Refusal.TOKEN);
    }
  }

  private static boolean named(String client, String packageName) {
    String prefix = client + ".watchfacepush.";
    return packageName != null
        && packageName.startsWith(prefix)
        && packageName.length() > prefix.length();
  }

  /** Reads and checks the face in {@code apk}, whose file it keeps. */
  private Pushed install(String client, String id, Path apk) throws Refused {
    if (apk == null) throw new Refused(Refusal.CONTENT);
    PackageInfo info;
    boolean code = false;
    boolean face = false;
    try (ZipFile zip = new ZipFile(apk.toFile())) {
      for (ZipEntry entry : Collections.list(zip.entries())) {
        String name = entry.getName();
        code |= name.endsWith(".dex") || name.startsWith("lib/");
      }
      ZipEntry manifest = zip.getEntry("AndroidManifest.xml");
      if (manifest != null) {
        try (InputStream in = zip.getInputStream(manifest)) {
          face = has(in.readAllBytes(), FORMAT);
        }
      }
      info =
          context
              .application()
              .getPackageManager()
              .getPackageArchiveInfo(apk.toString(), PackageManager.GET_META_DATA);
    } catch (IOException | RuntimeException e) {
      throw new Refused(Refusal.CONTENT);
    }
    if (info == null) throw new Refused(Refusal.CONTENT);
    if (code) throw new Refused(Refusal.CODE);
    if (!named(client, info.packageName)) throw new Refused(Refusal.NAME);
    if (!face) throw new Refused(Refusal.CONTENT);
    synchronized (this) {
      for (Pushed other : slots.values()) {
        if (!other.slot.getSlotId().equals(id)
            && other.slot.getPackageName().equals(info.packageName)) {
          throw new Refused(Refusal.NAME);
        }
      }
    }
    Map<String, String> metaData = new HashMap<>();
    Bundle all = info.applicationInfo == null ? null : info.applicationInfo.metaData;
    if (all != null) {
      for (String key : all.keySet()) metaData.put(key, String.valueOf(all.get(key)));
    }
    return new Pushed(
        new WatchFaceSlot(id, info.packageName, info.getLongVersionCode(), metaData),
        apk,
        compiler.compile(apk));
  }

  /** Whether a binary manifest has {@code text} among its strings, which are of either encoding. */
  private static boolean has(byte[] manifest, String text) {
    String bytes = new String(manifest, StandardCharsets.ISO_8859_1);
    byte[] wide = text.getBytes(StandardCharsets.UTF_16LE);
    return bytes.contains(text) || bytes.contains(new String(wide, StandardCharsets.ISO_8859_1));
  }

  /** The app may close its own as soon as the call returns, as it may over Binder. */
  private static ParcelFileDescriptor received(ParcelFileDescriptor apk) {
    try {
      return apk == null ? null : apk.dup();
    } catch (IOException e) {
      return null;
    }
  }

  private Path copy(ParcelFileDescriptor sent) throws IOException {
    if (sent == null) return null;
    if (folder == null) {
      folder = Files.createTempDirectory("apksim-watch-face-push-");
      folder.toFile().deleteOnExit();
    }
    Path file = Files.createTempFile(folder, "face-", ".apk");
    file.toFile().deleteOnExit();
    try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(sent)) {
      Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
    }
    return file;
  }

  private void forget(Pushed pushed) {
    delete(pushed.apk);
    compiler.forget(pushed.compiled);
  }

  private static void delete(Path file) {
    if (file != null) file.toFile().delete();
  }

  /** The app has done its part, so a face that nothing here can draw is no failure of its call. */
  private void show(Pushed pushed) throws Exception {
    onMain(
        () -> {
          try {
            context.command("watchface", "show", pushed.apk.toString());
          } catch (IllegalStateException e) {
            if (starting(e)) throw e;
            String name = pushed.slot.getPackageName();
            System.err.println("[facepush] " + name + " is not shown: " + e.getMessage());
          }
        });
  }

  /** {@link #shownFace}, for the thread of the requests. */
  private String face() throws Exception {
    String[] face = new String[1];
    onMain(() -> face[0] = shownFace());
    return face[0];
  }

  /** The package of the pushed or other face on the watch, or null with none. Main thread. */
  private String shownFace() throws Exception {
    if (context.testRun()) return null; // Which has no watch screens.
    String said = context.command("watchface");
    return said.startsWith("no watch face") ? null : said.split("[ /]", 2)[0];
  }

  private interface Step {
    void run() throws Exception;
  }

  /** An app may use the service as it starts, before apksim takes commands. */
  private static boolean starting(Throwable e) {
    return e instanceof IllegalStateException && String.valueOf(e.getMessage()).contains(STARTING);
  }

  private void onMain(Step step) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      try {
        once(step);
        return;
      } catch (ExecutionException e) {
        if (!starting(e.getCause()) || System.nanoTime() > end) throw e;
        Thread.sleep(50);
      }
    }
  }

  private void once(Step step) throws Exception {
    CompletableFuture<Void> done = new CompletableFuture<>();
    context.postOnMain(
        () -> {
          try {
            step.run();
            done.complete(null);
          } catch (IllegalStateException e) {
            done.completeExceptionally(e);
          } catch (RuntimeException | Error e) {
            // The app's own crash, which a command lets through and which has to end the app.
            done.completeExceptionally(e);
            throw e;
          } catch (Exception e) {
            done.completeExceptionally(e);
          }
        });
    done.get();
  }
}
