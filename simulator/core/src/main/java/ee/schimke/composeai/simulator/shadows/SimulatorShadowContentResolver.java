package ee.schimke.composeai.simulator.shadows;

import ee.schimke.composeai.simulator.DeviceProviders;
import android.content.ContentProvider;
import android.content.ContentProviderClient;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.IContentProvider;
import android.content.OperationApplicationException;
import android.content.res.AssetFileDescriptor;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.test.mock.MockContentResolver;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's {@code ContentResolver} shadow, whose {@code notifyChange} also tells the device's
 * other apps of a change to one of this app's providers ({@link DeviceProviders#notified}), so their
 * observers hear of it, as the system's content service tells every process. Added to the shadow
 * map by {@link SimulatorSandbox}.
 *
 * <p>A {@link MockContentResolver} resolves only the providers added to it, as on a device:
 * Robolectric's shadow looks every authority up in one registry the whole process shares, so its
 * operations answer from the mock's own providers here instead, and an authority it lacks resolves
 * to nothing. Robolectric's {@code query(Uri, String[], Bundle, CancellationSignal)} and {@code
 * acquireUnstableProvider(Uri)} are {@code final}, so those two still use the shared registry.
 */
@Implements(ContentResolver.class)
public class SimulatorShadowContentResolver extends ShadowContentResolver {

  /**
   * Set on a thread inside a notifyChange, whose overloads call one another: each change goes out
   * once, and another thread's change is its own.
   */
  private static final ThreadLocal<Boolean> notifying = ThreadLocal.withInitial(() -> false);

  @RealObject private ContentResolver resolver;

  private boolean isMock() {
    return resolver instanceof MockContentResolver;
  }

  /** The mock's provider for [authority]; null when it has none. Only for {@link #isMock}. */
  private ContentProvider mockProvider(String authority) {
    return ((MockContentResolver) resolver).provider(authority);
  }

  private ContentProvider mockProvider(Uri uri) {
    return mockProvider(uri.getAuthority());
  }

  private ContentProviderClient mockClient(String authority, boolean stable) {
    ContentProvider provider = mockProvider(authority);
    if (provider == null) return null;
    return ReflectionHelpers.callInstanceMethod(
        ShadowContentResolver.class,
        this,
        "getContentProviderClient",
        ClassParameter.from(ContentProvider.class, provider),
        ClassParameter.from(boolean.class, stable));
  }

  @Implementation
  @Override
  protected ContentProviderClient acquireContentProviderClient(Uri uri) {
    return isMock() ? mockClient(uri.getAuthority(), true) : super.acquireContentProviderClient(uri);
  }

  @Implementation
  @Override
  protected ContentProviderClient acquireContentProviderClient(String name) {
    return isMock() ? mockClient(name, true) : super.acquireContentProviderClient(name);
  }

  @Implementation
  @Override
  protected ContentProviderClient acquireUnstableContentProviderClient(Uri uri) {
    return isMock()
        ? mockClient(uri.getAuthority(), false)
        : super.acquireUnstableContentProviderClient(uri);
  }

  @Implementation
  @Override
  protected ContentProviderClient acquireUnstableContentProviderClient(String name) {
    return isMock() ? mockClient(name, false) : super.acquireUnstableContentProviderClient(name);
  }

  @Implementation
  @Override
  protected IContentProvider acquireUnstableProvider(String name) {
    if (!isMock()) return super.acquireUnstableProvider(name);
    ContentProvider provider = mockProvider(name);
    return provider == null
        ? null
        : ReflectionHelpers.callInstanceMethod(provider, "getIContentProvider");
  }

  private static void recordContactsAccess(Uri uri) {
    if (uri == null) return;
    String auth = uri.getAuthority();
    if ("com.android.contacts".equals(auth) || "contacts".equals(auth)) {
      ee.schimke.composeai.simulator.privacy.PrivacyAudit.recordAccess(
          "ContentResolver.query(" + auth + ")", "contacts", "Contacts", uri.toString());
    }
  }

  @Implementation
  @Override
  protected Cursor query(
      Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
    recordContactsAccess(uri);
    if (!isMock()) return super.query(uri, projection, selection, selectionArgs, sortOrder);
    ContentProvider provider = mockProvider(uri);
    return provider == null
        ? null
        : provider.query(uri, projection, selection, selectionArgs, sortOrder);
  }

  @Implementation
  @Override
  protected Cursor query(
      Uri uri,
      String[] projection,
      String selection,
      String[] selectionArgs,
      String sortOrder,
      CancellationSignal cancellationSignal) {
    recordContactsAccess(uri);
    if (!isMock()) {
      return super.query(uri, projection, selection, selectionArgs, sortOrder, cancellationSignal);
    }
    ContentProvider provider = mockProvider(uri);
    return provider == null
        ? null
        : provider.query(uri, projection, selection, selectionArgs, sortOrder, cancellationSignal);
  }

  @Implementation
  @Override
  protected String getType(Uri uri) {
    if (!isMock()) return super.getType(uri);
    ContentProvider provider = mockProvider(uri);
    return provider == null ? null : provider.getType(uri);
  }

  @Implementation
  @Override
  protected Uri insert(Uri uri, ContentValues values) {
    if (!isMock()) return super.insert(uri, values);
    ContentProvider provider = mockProvider(uri);
    return provider == null ? null : provider.insert(uri, values);
  }

  @Implementation
  @Override
  protected int bulkInsert(Uri uri, ContentValues[] values) {
    if (!isMock()) return super.bulkInsert(uri, values);
    ContentProvider provider = mockProvider(uri);
    return provider == null ? 0 : provider.bulkInsert(uri, values);
  }

  @Implementation
  @Override
  protected int update(Uri uri, ContentValues values, String where, String[] selectionArgs) {
    if (!isMock()) return super.update(uri, values, where, selectionArgs);
    ContentProvider provider = mockProvider(uri);
    return provider == null ? 0 : provider.update(uri, values, where, selectionArgs);
  }

  @Implementation
  @Override
  protected int delete(Uri uri, String where, String[] selectionArgs) {
    if (!isMock()) return super.delete(uri, where, selectionArgs);
    ContentProvider provider = mockProvider(uri);
    return provider == null ? 0 : provider.delete(uri, where, selectionArgs);
  }

  @Implementation
  @Override
  protected Bundle call(Uri uri, String method, String arg, Bundle extras) {
    if (!isMock()) return super.call(uri, method, arg, extras);
    ContentProvider provider = mockProvider(uri);
    return provider == null ? null : provider.call(method, arg, extras);
  }

  @Implementation
  @Override
  protected ContentProviderResult[] applyBatch(
      String authority, ArrayList<ContentProviderOperation> operations)
      throws OperationApplicationException {
    if (!isMock()) return super.applyBatch(authority, operations);
    ContentProvider provider = mockProvider(authority);
    if (provider == null) throw new IllegalArgumentException("Unknown authority " + authority);
    return provider.applyBatch(operations);
  }

  /**
   * File opens ({@code openFileDescriptor} and {@code openAssetFileDescriptor}, which a font load
   * through {@code FontsContract} makes), which Robolectric doesn't shadow: they reach the
   * provider through its {@code final} {@code acquireUnstableProvider(Uri)} and the shared
   * registry, which never holds a mock's providers.
   */
  @Implementation
  protected AssetFileDescriptor openAssetFileDescriptor(
      Uri uri, String mode, CancellationSignal cancellationSignal) throws FileNotFoundException {
    if (!isMock() || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
      try {
        return Shadow.directlyOn(
            resolver,
            ContentResolver.class,
            "openAssetFileDescriptor",
            ClassParameter.from(Uri.class, uri),
            ClassParameter.from(String.class, mode),
            ClassParameter.from(CancellationSignal.class, cancellationSignal));
      } catch (RuntimeException e) {
        // The reflective call wraps a checked exception; a provider's FileNotFoundException
        // reaches the caller as itself, as on a device.
        if (e.getCause() instanceof FileNotFoundException notFound) throw notFound;
        throw e;
      }
    }
    ContentProvider provider = mockProvider(uri);
    if (provider == null) throw new FileNotFoundException("No content provider: " + uri);
    return provider.openAssetFile(uri, mode, cancellationSignal);
  }

  @Implementation
  @Override
  protected InputStream openInputStream(Uri uri) throws FileNotFoundException {
    // file: and android.resource: URIs need no provider, on a mock as anywhere else.
    if (!isMock() || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
      return super.openInputStream(uri);
    }
    ContentProvider provider = mockProvider(uri);
    if (provider == null) throw new FileNotFoundException("No content provider: " + uri);
    AssetFileDescriptor file = provider.openAssetFile(uri, "r");
    if (file == null) throw new FileNotFoundException("No file: " + uri);
    try {
      return file.createInputStream();
    } catch (IOException e) {
      throw new FileNotFoundException("Unable to open " + uri + ": " + e);
    }
  }

  private void notifyAround(Collection<Uri> uris, int flags, Runnable delivery) {
    boolean outer = !notifying.get();
    if (outer) DeviceProviders.notified(uris, flags);
    notifying.set(true);
    try {
      delivery.run();
    } finally {
      if (outer) notifying.set(false);
    }
  }

  @Implementation
  @Override
  protected void notifyChange(Uri uri, ContentObserver observer) {
    notifyAround(List.of(uri), 0, () -> super.notifyChange(uri, observer));
  }

  @Implementation
  @Override
  protected void notifyChange(Uri uri, ContentObserver observer, boolean syncToNetwork) {
    notifyAround(List.of(uri), 0, () -> super.notifyChange(uri, observer, syncToNetwork));
  }

  @Implementation
  @Override
  protected void notifyChange(Uri uri, ContentObserver observer, int flags) {
    notifyAround(List.of(uri), flags, () -> super.notifyChange(uri, observer, flags));
  }

  @Implementation
  @Override
  protected void notifyChange(Collection<Uri> uris, ContentObserver observer, int flags) {
    notifyAround(uris, flags, () -> super.notifyChange(uris, observer, flags));
  }
}
