package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Context;
import ee.schimke.composeai.simulator.gms.utilities.BlockStoreSim;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.auth.blockstore.Blockstore} returning a simulated {@code
 * BlockstoreClient} backed by {@link BlockStoreSim}.
 */
@Implements(className = ShadowBlockstore.BLOCKSTORE, isInAndroidSdk = false)
public class ShadowBlockstore {

  public static final String BLOCKSTORE = "com.google.android.gms.auth.blockstore.Blockstore";
  private static final String BLOCKSTORE_CLIENT =
      "com.google.android.gms.auth.blockstore.BlockstoreClient";

  @Implementation
  protected static @ClassName(BLOCKSTORE_CLIENT) Object getClient(Context context) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowBlockstore.class.getClassLoader();
    String pkg = null;
    if (context != null) {
      try {
        pkg = context.getPackageName();
      } catch (RuntimeException ignored) {
      }
    }
    return BlockStoreSim.getOrCreate(context).createClient(loader, pkg);
  }
}
