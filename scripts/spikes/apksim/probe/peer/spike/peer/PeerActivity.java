package spike.peer;
public class PeerActivity extends android.app.Activity {
  @Override protected void onCreate(android.os.Bundle b) {
    super.onCreate(b);
    android.util.Log.i("SPIKE-PEER", "PeerActivity.onCreate in pid " + android.os.Process.myPid());
    android.widget.TextView t = new android.widget.TextView(this); t.setText("peer"); setContentView(t);
  }
}
