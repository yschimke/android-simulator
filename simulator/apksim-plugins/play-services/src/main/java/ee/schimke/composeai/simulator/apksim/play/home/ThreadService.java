package ee.schimke.composeai.simulator.apksim.play.home;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.IBinder;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * {@code IThreadNetworkService}, the service behind {@code ThreadNetworkClient}. An app reads what it added itself; for
 * any other network it gets a screen that asks the user, whose result has the credentials.
 */
final class ThreadService extends GmsBinder {
  private static final String CALLBACKS = "com.google.android.gms.threadnetwork.internal.";
  private static final String LIST_CALLBACK = CALLBACKS + "IThreadNetworkServiceCallbacks";
  private static final String PREFERRED_CALLBACK = CALLBACKS + "IGetPreferredCredentialsCallback";
  private static final String BY_PAN_ID_CALLBACK = CALLBACKS + "IGetCredentialsByExtendedPanIdCallback";
  private static final int DEVELOPER_ERROR = 10;
  /** The client makes "none" of it. */
  private static final int NOT_FOUND = 44004;

  ThreadService() {
    super("com.google.android.gms.threadnetwork.internal.IThreadNetworkService", List.of("threadnetwork 9", "get_all_active_credentials 2",
        "get_credentials_by_xpanid 1", "custom_consent_dialog 1"));
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    IBinder callback = data.readStrongBinder();
    switch (code) {
      case 1 -> {
        byte[] id = readArgument(data).bytes(2);
        byte[] dataset = readArgument(data).bytes(1);
        int failure = ThreadNetworks.failure();
        sendStatus(callback, failure != 0 ? failure : ThreadNetworks.put(id, dataset, true) ? STATUS_SUCCESS : DEVELOPER_ERROR, null);
      }
      case 2 -> {
        int failure = ThreadNetworks.failure();
        if (failure == 0) ThreadNetworks.remove(readArgument(data).bytes(2));
        sendStatus(callback, failure, null);
      }
      case 4 -> list(callback, c -> c.own());
      case 6 -> {
        String id = HexFormat.of().formatHex(readArgument(data).bytes(2));
        list(callback, c -> c.own() && c.id().equals(id));
      }
      case 8, 14 -> one(callback, PREFERRED_CALLBACK, ThreadNetworks.preferred());
      case 9 -> {
        byte[] dataset = readArgument(data).bytes(1);
        ThreadNetworks.Credentials preferred = ThreadNetworks.preferred();
        int failure = ThreadNetworks.failure();
        send(callback, CALLBACKS + "IIsPreferredCredentialsCallback", 1, p -> {
          status(p, failure != 0 ? failure : preferred == null ? NOT_FOUND : STATUS_SUCCESS);
          p.writeInt(preferred != null && preferred.same(dataset) ? 1 : 0);
        });
      }
      case 5, 15 -> {
        byte[] panId = code == 5 ? data.createByteArray() : readArgument(data).bytes(1);
        one(callback, BY_PAN_ID_CALLBACK, ThreadNetworks.all().stream()
            .filter(c -> Arrays.equals(c.extendedPanId(), panId)).findFirst().orElse(null));
      }
      case 12 -> {
        List<ThreadNetworks.Credentials> all = ThreadNetworks.all();
        sender(callback, CALLBACKS + "IGetAllActiveCredentialsCallback", all, i -> i.putExtra("com.google.android.gms.threadnetwork.EXTRA_THREAD_CREDENTIALS_LIST",
            SafeParcels.bytes(p -> {
              p.writeInt(all.size());
              for (ThreadNetworks.Credentials c : all) {
                p.writeInt(1);
                c.write(p);
              }
            })));
      }
      default -> {
        return false;
      }
    }
    reply.writeNoException();
    return true;
  }

  private static void list(IBinder callback, Predicate<ThreadNetworks.Credentials> which) {
    int failure = ThreadNetworks.failure();
    List<ThreadNetworks.Credentials> found = failure != 0 ? List.of() : ThreadNetworks.all().stream().filter(which).toList();
    send(callback, LIST_CALLBACK, 1, p -> {
      status(p, failure);
      p.writeInt(found.size());
      for (ThreadNetworks.Credentials c : found) {
        p.writeInt(1);
        c.write(p);
      }
    });
  }

  private static void one(IBinder callback, String descriptor, ThreadNetworks.Credentials found) {
    sender(callback, descriptor, found == null ? List.of() : List.of(found),
        i -> i.putExtra("com.google.android.gms.threadnetwork.EXTRA_THREAD_CREDENTIALS", SafeParcels.bytes(found::write)));
  }

  /** An IntentSender whose screen asks for {@code found}, and gives what {@code extra} adds. */
  private static void sender(IBinder callback, String descriptor, List<ThreadNetworks.Credentials> found, Consumer<Intent> extra) {
    int failure = ThreadNetworks.failure();
    int code = failure != 0 ? failure : found.isEmpty() ? NOT_FOUND : STATUS_SUCCESS;
    PendingIntent screen = code != STATUS_SUCCESS ? null : Home.screen((over, answer) ->
        ThreadNetworks.screen().go(over, "Share Thread network (made up)",
            String.join("\n", found.stream().map(ThreadNetworks.Credentials::name).toList()), "Allow", how -> {
              Intent result = new Intent();
              if (how.equals(Home.How.OK)) extra.accept(result);
              answer.deliver(how.equals(Home.How.OK) ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
            }));
    send(callback, descriptor, 1, p -> {
      status(p, code);
      p.writeInt(screen == null ? 0 : 1);
      if (screen != null) screen.getIntentSender().writeToParcel(p, 0);
    });
  }

  private static void status(Parcel p, int code) {
    p.writeInt(1);
    writeStatus(p, code, null, null);
  }
}
