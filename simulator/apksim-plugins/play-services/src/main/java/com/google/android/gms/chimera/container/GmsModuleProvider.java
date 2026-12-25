package com.google.android.gms.chimera.container;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;

/**
 * The provider of Play services' modules, which the clients want to see there. It has no answer to anything: a client
 * then goes to DynamiteLoaderImpl for a module, and binds a service by its action.
 */
public final class GmsModuleProvider extends ContentProvider {
  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public Cursor query(Uri uri, String[] columns, String where, String[] arguments, String order) {
    return null;
  }

  @Override
  public String getType(Uri uri) {
    return null;
  }

  @Override
  public Uri insert(Uri uri, ContentValues values) {
    return null;
  }

  @Override
  public int delete(Uri uri, String where, String[] arguments) {
    return 0;
  }

  @Override
  public int update(Uri uri, ContentValues values, String where, String[] arguments) {
    return 0;
  }

  /** Robolectric's instrumented ContentProvider needs it of a subclass compiled here (PickedFiles). */
  public Object $$robo$getData() {
    try {
      java.lang.reflect.Field f = ContentProvider.class.getDeclaredField("__robo_data__");
      return f.get(this);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }
}
