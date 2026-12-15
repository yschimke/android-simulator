package spike.peer;
public class PeerService extends android.app.Service {
  @Override public android.os.IBinder onBind(android.content.Intent i) {
    android.util.Log.i("SPIKE-PEER", "PeerService.onBind in pid " + android.os.Process.myPid());
    return new android.os.Binder();
  }
}
