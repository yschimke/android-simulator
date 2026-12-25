package ee.schimke.composeai.samples.play.home;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import com.google.android.gms.home.matter.commissioning.CommissioningCompleteMetadata;
import com.google.android.gms.home.matter.commissioning.CommissioningRequestMetadata;
import com.google.android.gms.home.matter.commissioning.CommissioningService;
import com.google.android.gms.home.matter.commissioning.Room;
import java.util.List;

/** Adds a device to the app's own network, or would: it says at once that it has. */
public final class Adding extends Service implements CommissioningService.Callback {
  /** The error it says instead, 0 for none. */
  static volatile int error;
  static volatile String heard;
  static volatile String told;

  private CommissioningService service;

  @Override
  public void onCreate() {
    super.onCreate();
    service = new CommissioningService.Builder(this).setCallback(this).build();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return service.asBinder();
  }

  @Override
  public void onCommissioningRequested(CommissioningRequestMetadata asked) {
    heard = asked.getDeviceDescriptor().getVendorId() + " " + asked.getDeviceDescriptor().getProductId() + " " + asked.getPasscode() + " "
        + asked.getNetworkLocation().getFormattedIpAddress() + " " + asked.getNetworkLocation().getPort();
    (error != 0 ? service.sendCommissioningError(error)
        : service.sendCommissioningComplete(CommissioningCompleteMetadata.builder().setToken("token-1").setRooms(List.of(Room.create("Hall"))).build()))
        .addOnCompleteListener(t -> told = t.isSuccessful() ? "ok" : "" + t.getException());
  }
}
