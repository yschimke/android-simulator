package spike.peer;
public class PeerReceiver extends android.content.BroadcastReceiver {
  @Override public void onReceive(android.content.Context c, android.content.Intent i) {
    android.util.Log.i("SPIKE-PEER", "PeerReceiver.onReceive " + i + " in pid " + android.os.Process.myPid());
  }
}
