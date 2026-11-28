package ee.schimke.composeai.simulator.shadows.play;

import android.content.Context;
import ee.schimke.composeai.simulator.play.core.PlayCore;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.play.core.review.ReviewManagerFactory} returning a simulated
 * {@code ReviewManager} backed by {@link PlayCore}.
 */
@Implements(className = ShadowReviewManagerFactory.FACTORY, isInAndroidSdk = false)
public class ShadowReviewManagerFactory {

  public static final String FACTORY =
      "com.google.android.play.core.review.ReviewManagerFactory";
  private static final String MANAGER =
      "com.google.android.play.core.review.ReviewManager";

  @Implementation
  protected static @ClassName(MANAGER) Object create(Context context) {
    ClassLoader loader =
        context != null
            ? context.getClassLoader()
            : ShadowReviewManagerFactory.class.getClassLoader();
    return PlayCore.getOrCreate().createReviewManager(loader);
  }
}
