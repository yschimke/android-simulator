package android.test.mock;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.Context;
import android.content.IContentProvider;
import android.database.ContentObserver;
import android.net.Uri;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.util.ReflectionHelpers;

/**
 * The {@code android.test.mock} shared library's {@code MockContentResolver}, which a test APK
 * declares with {@code <uses-library android:name="android.test.mock">} and a device provides.
 * Nothing else here provides it, and the converter's stand-in for a missing class is an interface,
 * so {@code new MockContentResolver()} failed with {@code InstantiationError}.
 *
 * <p>As on a device, it resolves only the providers added to it and drops change notifications.
 * Robolectric's {@code ContentResolver} shadow answers queries and opens files from its own
 * registry, so a provider added here is registered there too, under its authority.
 */
public class MockContentResolver extends ContentResolver {

  private final Map<String, ContentProvider> providers = new HashMap<>();

  public MockContentResolver() {
    this(null);
  }

  public MockContentResolver(Context context) {
    super(context);
  }

  /** Resolves [name] (an authority) to [provider]. */
  public void addProvider(String name, ContentProvider provider) {
    providers.put(name, provider);
    ShadowContentResolver.registerProviderInternal(name, provider);
  }

  // ContentResolver's hidden provider lookups, which a device's MockContentResolver overrides too.

  protected IContentProvider acquireProvider(Context context, String name) {
    return acquireExistingProvider(context, name);
  }

  protected IContentProvider acquireExistingProvider(Context context, String name) {
    ContentProvider provider = providers.get(name);
    if (provider == null) return null;
    return (IContentProvider) ReflectionHelpers.callInstanceMethod(provider, "getIContentProvider");
  }

  public boolean releaseProvider(IContentProvider provider) {
    return true;
  }

  protected IContentProvider acquireUnstableProvider(Context context, String name) {
    return acquireProvider(context, name);
  }

  public boolean releaseUnstableProvider(IContentProvider provider) {
    return releaseProvider(provider);
  }

  public void unstableProviderDied(IContentProvider provider) {}

  @Override
  public void notifyChange(Uri uri, ContentObserver observer) {}

  @Override
  public void notifyChange(Uri uri, ContentObserver observer, boolean syncToNetwork) {}

  @Override
  public void notifyChange(Uri uri, ContentObserver observer, int flags) {}

  @Override
  public void notifyChange(Collection<Uri> uris, ContentObserver observer, int flags) {}
}
