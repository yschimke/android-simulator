package spike.peer;
import android.content.ContentValues; import android.database.Cursor; import android.database.MatrixCursor; import android.net.Uri;
public class PeerProvider extends android.content.ContentProvider {
  @Override public boolean onCreate() { android.util.Log.i("SPIKE-PEER", "PeerProvider.onCreate pid " + android.os.Process.myPid()); return true; }
  @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
    MatrixCursor c = new MatrixCursor(new String[] {"v"}); c.addRow(new Object[] {"from-peer"}); return c; }
  @Override public String getType(Uri u) { return null; }
  @Override public Uri insert(Uri u, ContentValues v) { return null; }
  @Override public int delete(Uri u, String s, String[] a) { return 0; }
  @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
