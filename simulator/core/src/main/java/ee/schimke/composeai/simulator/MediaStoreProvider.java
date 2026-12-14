package ee.schimke.composeai.simulator;

import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadows.ShadowContentResolver;

/**
 * In-process {@code MediaStore} content provider ({@code content://media/...}) backed by the
 * simulated external storage ({@link DocumentsStore#root()}). Supports {@code insert}, {@code
 * query}, {@code openFile}, {@code openAssetFile}, {@code update}, {@code delete}, and {@code
 * MediaScannerConnection.scanFile} indexing so apps and storage libraries (e.g. ModernStorage) can
 * create, stream, scan, and query MediaStore entries without a real MediaProvider process.
 *
 * <p>A device of several apps ({@code --install}, {@code --apps}) has one MediaStore, as it has one
 * MediaProvider: the index is a file in the {@code /sdcard} they share ({@link
 * DevicePeers#SDCARD_PROPERTY}), locked for each call, so an item one app inserts has the same id
 * in every app. Each item records the app that inserted it ({@code OWNER_PACKAGE_NAME}), and the
 * others see it as scoped storage lets them (API 29+):
 *
 * <ul>
 *   <li>an item {@code IS_PENDING} is its owner's alone, and a collection query leaves it out
 *       for every app, as {@code QUERY_ARG_MATCH_PENDING}'s default does;
 *   <li>another app's images, video and audio are visible with {@code READ_MEDIA_IMAGES} /
 *       {@code _VIDEO} / {@code _AUDIO} (before API 33's target, {@code READ_EXTERNAL_STORAGE});
 *       its downloads and other files are not;
 *   <li>only the owner updates, deletes or writes an item: another app gets a {@code
 *       SecurityException}, where a device asks the person ({@code RecoverableSecurityException});
 *   <li>an item its owner grants another app (an intent's {@code FLAG_GRANT_*}, an activity
 *       result's, {@code grantUriPermission}) that app reads, or writes, with no storage
 *       permission, until {@code revokeUriPermission}.
 * </ul>
 *
 * Changing {@code DISPLAY_NAME} or {@code RELATIVE_PATH} moves the file, as on a device.
 */
public final class MediaStoreProvider extends ContentProvider {

  static final String AUTHORITY = MediaStore.AUTHORITY;

  private static final String[] DEFAULT_COLUMNS = {
    MediaStore.MediaColumns._ID,
    MediaStore.MediaColumns.DATA,
    MediaStore.MediaColumns.DISPLAY_NAME,
    MediaStore.MediaColumns.MIME_TYPE,
    MediaStore.MediaColumns.SIZE,
    MediaStore.MediaColumns.DATE_ADDED,
    MediaStore.MediaColumns.DATE_MODIFIED,
    MediaStore.MediaColumns.DATE_TAKEN,
    MediaStore.MediaColumns.RELATIVE_PATH,
    MediaStore.MediaColumns.TITLE,
  };

  private static final AtomicLong NEXT_ID = new AtomicLong(1);
  private static final Map<Long, Entry> BY_ID = new ConcurrentHashMap<>();
  private static final Map<String, Entry> BY_PATH = new ConcurrentHashMap<>();

  private static final class Entry {
    final long id;
    final Uri uri;
    File file;
    String displayName;
    String mimeType;
    String relativePath;
    final long dateAddedSeconds;
    long dateModifiedSeconds;
    final long dateTakenMillis;
    /** The app that inserted it; null for a file the scanner found, which every app sees. */
    String owner;
    /** {@code IS_PENDING}: still being written, its owner's alone. */
    boolean pending;
    /** The apps its owner granted it to, with the {@code FLAG_GRANT_*} modes granted. */
    final Map<String, Integer> grants = new java.util.HashMap<>();

    Entry(
        long id,
        Uri uri,
        File file,
        String displayName,
        String mimeType,
        String relativePath,
        long nowMillis) {
      this(id, uri, file, displayName, mimeType, relativePath, nowMillis, nowMillis);
    }

    Entry(
        long id,
        Uri uri,
        File file,
        String displayName,
        String mimeType,
        String relativePath,
        long addedMillis,
        long takenMillis) {
      this.id = id;
      this.uri = uri;
      this.file = file;
      this.displayName = displayName;
      this.mimeType = mimeType;
      this.relativePath = relativePath;
      this.dateAddedSeconds = addedMillis / 1000L;
      this.dateModifiedSeconds = addedMillis / 1000L;
      this.dateTakenMillis = takenMillis;
    }
  }

  /** The app this provider answers, as the caller MediaProvider sees. */
  private static volatile Context app;

  /** The index the device's apps share, in their {@code /sdcard}; null for an app alone. */
  private static volatile Path shared;

  /** Registers the provider for {@link MediaStore#AUTHORITY} and resets any prior state. */
  public static void install(Context context) {
    BY_ID.clear();
    BY_PATH.clear();
    app = context;
    String sdcard = System.getProperty(DevicePeers.SDCARD_PROPERTY);
    shared =
        sdcard == null || sdcard.isEmpty() ? null : Path.of(sdcard, "Android", ".media-store.json");
    ProviderInfo info = new ProviderInfo();
    info.authority = AUTHORITY;
    info.packageName = "com.android.providers.media.module";
    info.name = MediaStoreProvider.class.getName();
    info.exported = true;
    info.grantUriPermissions = true;
    MediaStoreProvider provider = new MediaStoreProvider();
    provider.attachInfo(context, info);
    ShadowContentResolver.registerProviderInternal(AUTHORITY, provider);
  }

  private static final String DEVICE_STORAGE_ROOT = "/storage/emulated/0";

  /**
   * Registers or updates a scanned file in the MediaStore index, returning its {@code
   * content://media/external/.../<id>} URI for {@code MediaScannerConnection.scanFile}.
   */
  public static Uri registerScannedFile(File file, String mimeType) {
    if (file == null) return null;
    return index(true, () -> scanned(file, mimeType));
  }

  private static Uri scanned(File file, String mimeType) {
    File resolved = resolveBackingFile(file);
    String abs = resolved.getAbsolutePath();
    Entry existing = BY_PATH.get(abs);
    if (existing != null) {
      if (mimeType != null && !mimeType.isEmpty()) existing.mimeType = mimeType;
      if (resolved.exists()) existing.dateModifiedSeconds = resolved.lastModified() / 1000L;
      return existing.uri;
    }
    String name = resolved.getName();
    String resolvedMime =
        (mimeType != null && !mimeType.isEmpty()) ? mimeType : DocumentsStore.mimeType(name);
    Uri collection = collectionForMime(resolvedMime);
    long id = NEXT_ID.getAndIncrement();
    Uri itemUri = ContentUris.withAppendedId(collection, id);
    String relPath = relativePathOf(resolved);
    long now =
        resolved.exists() && resolved.lastModified() > 0
            ? resolved.lastModified()
            : System.currentTimeMillis();
    Entry entry = new Entry(id, itemUri, resolved, name, resolvedMime, relPath, now);
    BY_ID.put(id, entry);
    BY_PATH.put(abs, entry);
    return itemUri;
  }

  private static File resolveBackingFile(File file) {
    String path = file.getPath();
    if (path.equals(DEVICE_STORAGE_ROOT)) return DocumentsStore.root();
    if (path.startsWith(DEVICE_STORAGE_ROOT + "/")) {
      return new File(DocumentsStore.root(), path.substring(DEVICE_STORAGE_ROOT.length() + 1));
    }
    return file;
  }

  private static String deviceDataPath(File file) {
    File root = DocumentsStore.root();
    if (root != null) {
      String base = root.getAbsoluteFile().toPath().normalize().toString();
      String path = file.getAbsoluteFile().toPath().normalize().toString();
      if (path.equals(base)) return DEVICE_STORAGE_ROOT;
      if (path.startsWith(base + File.separator)) {
        return DEVICE_STORAGE_ROOT + "/" + path.substring(base.length() + 1);
      }
    }
    return file.getAbsolutePath();
  }

  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public Uri insert(Uri uri, ContentValues values) {
    return index(true, () -> inserted(uri, values));
  }

  private static Uri inserted(Uri uri, ContentValues values) {
    ContentValues v = values != null ? values : new ContentValues();
    long id = NEXT_ID.getAndIncrement();
    String dataPath = v.getAsString(MediaStore.MediaColumns.DATA);
    String displayName = v.getAsString(MediaStore.MediaColumns.DISPLAY_NAME);
    String mimeType = v.getAsString(MediaStore.MediaColumns.MIME_TYPE);
    String relativePath = v.getAsString(MediaStore.MediaColumns.RELATIVE_PATH);

    if ((displayName == null || displayName.isEmpty()) && dataPath != null && !dataPath.isEmpty()) {
      displayName = new File(dataPath).getName();
    }
    if (displayName == null || displayName.isEmpty()) {
      displayName = "media-" + id;
    }
    if (mimeType == null || mimeType.isEmpty()) {
      mimeType = DocumentsStore.mimeType(displayName);
    }

    File file;
    if (dataPath != null && !dataPath.isEmpty()) {
      file = new File(dataPath);
      if (relativePath == null) relativePath = relativePathOf(file);
    } else {
      String dirPath;
      if (relativePath != null && !relativePath.trim().isEmpty()) {
        dirPath = relativePath.trim();
        // Legacy callers sometimes pass "$directory/$filename" in RELATIVE_PATH.
        if (dirPath.endsWith("/" + displayName)) {
          dirPath = dirPath.substring(0, dirPath.length() - displayName.length() - 1);
        }
        while (dirPath.startsWith("/")) dirPath = dirPath.substring(1);
        while (dirPath.endsWith("/")) dirPath = dirPath.substring(0, dirPath.length() - 1);
      } else {
        dirPath = defaultDirectory(uri, mimeType);
      }
      relativePath = dirPath.isEmpty() ? "" : dirPath + "/";
      File dir = dirPath.isEmpty() ? DocumentsStore.root() : new File(DocumentsStore.root(), dirPath);
      dir.mkdirs();
      displayName =
          DocumentIds.unique(
              displayName,
              candidate -> {
                File f = new File(dir, candidate);
                return f.exists() || BY_PATH.containsKey(f.getAbsolutePath());
              });
      file = new File(dir, displayName);
    }
    if (file.getParentFile() != null) file.getParentFile().mkdirs();
    try {
      if (!file.exists()) file.createNewFile();
    } catch (IOException ignored) {
      // openFile will retry / report if truly unwritable.
    }

    Uri itemUri = ContentUris.withAppendedId(uri, id);
    Entry entry =
        new Entry(id, itemUri, file, displayName, mimeType, relativePath, System.currentTimeMillis());
    entry.owner = self();
    Integer pending = v.getAsInteger(MediaStore.MediaColumns.IS_PENDING);
    entry.pending = pending != null && pending != 0;
    BY_ID.put(id, entry);
    BY_PATH.put(file.getAbsolutePath(), entry);
    return itemUri;
  }

  @Override
  public Cursor query(
      Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
    String[] cols = projection != null && projection.length > 0 ? projection : DEFAULT_COLUMNS;
    return index(
        false,
        () -> {
          MatrixCursor cursor = new MatrixCursor(cols);
          long id = parseId(uri);
          if (id >= 0) {
            Entry entry = BY_ID.get(id);
            if (entry != null && visible(entry, uri)) addRow(cursor, cols, entry);
            return cursor;
          }
          for (Entry entry : matchingEntries(uri, selection, selectionArgs)) {
            if (!entry.pending) addRow(cursor, cols, entry);
          }
          return cursor;
        });
  }

  @Override
  public String getType(Uri uri) {
    long id = parseId(uri);
    if (id < 0) return null;
    return index(
        false,
        () -> {
          Entry entry = BY_ID.get(id);
          return entry != null && visible(entry, uri) ? entry.mimeType : null;
        });
  }

  @Override
  public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
    if (values == null) return 0;
    return index(
        true,
        () -> {
          List<Entry> targets = writableTargets(uri, selection, selectionArgs);
          for (Entry entry : targets) {
            String newName = values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME);
            String newRel = values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH);
            if ((newName != null && !newName.isEmpty()) || newRel != null) {
              move(
                  entry,
                  newName != null && !newName.isEmpty() ? newName : entry.displayName,
                  newRel != null ? newRel : entry.relativePath);
            }
            String newMime = values.getAsString(MediaStore.MediaColumns.MIME_TYPE);
            if (newMime != null && !newMime.isEmpty()) entry.mimeType = newMime;
            if (values.containsKey(MediaStore.MediaColumns.IS_PENDING)) {
              Integer pending = values.getAsInteger(MediaStore.MediaColumns.IS_PENDING);
              entry.pending = pending != null && pending != 0;
            }
            entry.dateModifiedSeconds = System.currentTimeMillis() / 1000L;
          }
          return targets.size();
        });
  }

  @Override
  public int delete(Uri uri, String selection, String[] selectionArgs) {
    return index(
        true,
        () -> {
          List<Entry> targets = writableTargets(uri, selection, selectionArgs);
          for (Entry entry : targets) {
            BY_ID.remove(entry.id);
            BY_PATH.remove(entry.file.getAbsolutePath());
            if (entry.file.exists()) {
              entry.file.delete();
            }
          }
          return targets.size();
        });
  }

  /**
   * The file of [entry] renamed to [name] in [relativePath], as MediaProvider moves it when
   * those columns change; numbered when the name is taken there.
   */
  private static void move(Entry entry, String name, String relativePath) {
    String dirPath = relativePath == null ? "" : relativePath.trim();
    while (dirPath.startsWith("/")) dirPath = dirPath.substring(1);
    while (dirPath.endsWith("/")) dirPath = dirPath.substring(0, dirPath.length() - 1);
    File root = DocumentsStore.root();
    File dir = dirPath.isEmpty() ? root : new File(root, dirPath);
    File target = new File(dir, name);
    if (target.getAbsoluteFile().equals(entry.file.getAbsoluteFile())) return;
    dir.mkdirs();
    String unique =
        DocumentIds.unique(
            name,
            candidate -> {
              File f = new File(dir, candidate);
              return f.exists() || BY_PATH.containsKey(f.getAbsolutePath());
            });
    target = new File(dir, unique);
    if (entry.file.exists() && !entry.file.renameTo(target)) {
      throw new IllegalStateException("cannot move " + entry.file + " to " + target);
    }
    BY_PATH.remove(entry.file.getAbsolutePath());
    entry.file = target;
    entry.displayName = unique;
    entry.relativePath = dirPath.isEmpty() ? "" : dirPath + "/";
    BY_PATH.put(target.getAbsolutePath(), entry);
  }

  @Override
  public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
    return openFile(uri, mode, null);
  }

  @Override
  public ParcelFileDescriptor openFile(Uri uri, String mode, CancellationSignal signal)
      throws FileNotFoundException {
    long id = parseId(uri);
    Entry entry = id >= 0 ? index(false, () -> BY_ID.get(id)) : null;
    int flags = ParcelFileDescriptor.parseMode(mode != null ? mode : "r");
    // MODE_READ_WRITE has MODE_WRITE_ONLY's bit, and MODE_READ_ONLY's.
    boolean write = (flags & ParcelFileDescriptor.MODE_WRITE_ONLY) != 0;
    boolean read = (flags & ParcelFileDescriptor.MODE_READ_ONLY) != 0;
    boolean writeGrant =
        entry != null
            && grantedHere(entry, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
    // Reading takes seeing the item; writing alone ("w") a write grant also allows.
    boolean reachable =
        entry != null && (visible(entry, uri) || (write && !read && writeGrant));
    if (!reachable) throw new FileNotFoundException("No MediaStore entry for " + uri);
    if (write && !owned(entry) && !writeGrant) {
      throw new SecurityException(self() + " has no access to " + uri);
    }
    if ((flags & ParcelFileDescriptor.MODE_CREATE) != 0 && entry.file.getParentFile() != null) {
      entry.file.getParentFile().mkdirs();
    }
    return ParcelFileDescriptor.open(entry.file, flags);
  }

  @Override
  public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
    return openAssetFile(uri, mode, null);
  }

  @Override
  public AssetFileDescriptor openAssetFile(Uri uri, String mode, CancellationSignal signal)
      throws FileNotFoundException {
    ParcelFileDescriptor pfd = openFile(uri, mode, signal);
    return new AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH);
  }

  /**
   * What an update or delete of [uri] changes: the item it names, which must be this app's own, or
   * this app's own items of the collection that match.
   */
  private static List<Entry> writableTargets(Uri uri, String selection, String[] selectionArgs) {
    long id = parseId(uri);
    if (id >= 0) {
      Entry entry = BY_ID.get(id);
      boolean writeGrant =
          entry != null
              && grantedHere(entry, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
      // A write grant reaches the item even when reading it is not allowed.
      if (entry == null || (!visible(entry, uri) && !writeGrant)) return List.of();
      if (!owned(entry) && !writeGrant) {
        throw new SecurityException(self() + " has no access to " + uri);
      }
      return List.of(entry);
    }
    List<Entry> out = new ArrayList<>();
    for (Entry entry : matchingEntries(uri, selection, selectionArgs)) {
      if (owned(entry)) out.add(entry);
    }
    return out;
  }

  /** The package of the app this provider answers. */
  private static String self() {
    Context context = app;
    return context == null ? null : context.getPackageName();
  }

  /** Whether this app may change [entry]: its own, or one the scanner found. */
  private static boolean owned(Entry entry) {
    return entry.owner == null || entry.owner.equals(self());
  }

  /** Whether [entry]'s owner granted this app [mode] ({@code FLAG_GRANT_READ/WRITE_URI_PERMISSION}). */
  private static boolean grantedHere(Entry entry, int mode) {
    Integer flags = entry.grants.get(self());
    return flags != null && (flags & mode) != 0;
  }

  /**
   * This app grants [pkg] [uri], an item of its own, as [flags] say: an intent it sends with
   * {@code FLAG_GRANT_*}, an activity result's, or {@code grantUriPermission}. The other app then
   * opens that one item without a storage permission, as on a device.
   */
  static void grant(String pkg, Uri uri, int flags) {
    int modes =
        flags
            & (android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
    long id = parseId(uri);
    if (modes == 0 || id < 0 || pkg == null) return;
    index(
        true,
        () -> {
          Entry entry = BY_ID.get(id);
          if (entry != null && entry.owner != null && entry.owner.equals(self())) {
            entry.grants.merge(pkg, modes, (a, b) -> a | b);
          }
          return null;
        });
  }

  /** {@code revokeUriPermission} of [uri], an item of this app's: [flags]' modes, from every app. */
  static void revoke(Uri uri, int flags) {
    long id = parseId(uri);
    if (id < 0) return;
    index(
        true,
        () -> {
          Entry entry = BY_ID.get(id);
          if (entry != null && owned(entry)) {
            entry.grants.replaceAll((pkg, modes) -> modes & ~flags);
            entry.grants.values().removeIf(modes -> modes == 0);
          }
          return null;
        });
  }

  /** Whether this app sees [entry], as scoped storage lets it, through [uri]'s collection. */
  private static boolean visible(Entry entry, Uri uri) {
    if (owned(entry)) return true;
    if (entry.pending) return false;
    if (grantedHere(entry, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)) return true;
    if (uri.getPathSegments().contains("downloads")) return false;
    String mime = entry.mimeType == null ? "" : entry.mimeType.toLowerCase(Locale.ROOT);
    boolean visual = mime.startsWith("image/") || mime.startsWith("video/");
    String permission;
    if (mime.startsWith("image/")) permission = "android.permission.READ_MEDIA_IMAGES";
    else if (mime.startsWith("video/")) permission = "android.permission.READ_MEDIA_VIDEO";
    else if (mime.startsWith("audio/")) permission = "android.permission.READ_MEDIA_AUDIO";
    else return holds("android.permission.MANAGE_EXTERNAL_STORAGE");
    Context context = app;
    if (context != null && context.getApplicationInfo().targetSdkVersion < 33) {
      permission = "android.permission.READ_EXTERNAL_STORAGE";
    }
    if (holds(permission) || holds("android.permission.MANAGE_EXTERNAL_STORAGE")) return true;
    // Android 14 (API 34+): partial photo/video access via READ_MEDIA_VISUAL_USER_SELECTED.
    return visual
        && android.os.Build.VERSION.SDK_INT >= 34
        && holds(PermissionModel.VISUAL_USER_SELECTED);
  }

  /**
   * Android 14 (API 34+): {@code OWNER_PACKAGE_NAME} for another app's media is redacted when that
   * app is not visible to the caller (package visibility: its {@code <queries>}, or {@code
   * QUERY_ALL_PACKAGES}).
   */
  private static String visibleOwner(Entry entry) {
    if (entry.owner == null || owned(entry)) return entry.owner;
    if (android.os.Build.VERSION.SDK_INT >= 34 && PackageVisibility.hiddenFromApp(entry.owner)) {
      return null;
    }
    return entry.owner;
  }

  private static boolean holds(String permission) {
    Context context = app;
    return context != null
        && context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
  }

  private static List<Entry> matchingEntries(Uri uri, String selection, String[] selectionArgs) {
    List<String> segments = uri.getPathSegments();
    String requiredPrefix = null;
    if (segments.contains("images")) requiredPrefix = "image/";
    else if (segments.contains("video")) requiredPrefix = "video/";
    else if (segments.contains("audio")) requiredPrefix = "audio/";

    List<Entry> out = new ArrayList<>();
    for (Entry entry : BY_ID.values()) {
      if (requiredPrefix != null
          && (entry.mimeType == null || !entry.mimeType.startsWith(requiredPrefix))) {
        continue;
      }
      if (!visible(entry, uri)) continue;
      if (!matchesSelection(entry, selection, selectionArgs)) continue;
      out.add(entry);
    }
    return out;
  }

  /** Evaluates AND-joined {@code col = ?} / {@code col = 'val'} predicates; rejects others. */
  private static boolean matchesSelection(Entry entry, String selection, String[] selectionArgs) {
    if (selection == null || selection.isBlank()) return true;
    int argIdx = 0;
    for (String raw : CalendarProvider.splitAndClauses(selection)) {
      String clause = raw.trim();
      while (clause.startsWith("(") && clause.endsWith(")")) {
        clause = clause.substring(1, clause.length() - 1).trim();
      }
      int eq = clause.indexOf('=');
      if (eq <= 0 || "!<>".indexOf(clause.charAt(eq - 1)) >= 0) {
        throw new IllegalArgumentException("Unsupported MediaStore selection: " + selection);
      }
      String col = clause.substring(0, eq).trim();
      String rhs = clause.substring(eq + 1).trim();
      if (rhs.startsWith("=")) {
        throw new IllegalArgumentException("Unsupported MediaStore selection: " + selection);
      }
      String expected;
      if ("?".equals(rhs)) {
        if (selectionArgs == null || argIdx >= selectionArgs.length) return false;
        expected = selectionArgs[argIdx++];
      } else if (rhs.startsWith("'") && rhs.endsWith("'") && rhs.length() >= 2) {
        expected = rhs.substring(1, rhs.length() - 1).replace("''", "'");
      } else if (rhs.indexOf('=') >= 0) {
        throw new IllegalArgumentException("Unsupported MediaStore selection: " + selection);
      } else {
        expected = rhs;
      }
      boolean matched =
          switch (col) {
            case MediaStore.MediaColumns._ID -> String.valueOf(entry.id).equals(expected);
            case MediaStore.MediaColumns.DATA ->
                entry.file.getAbsolutePath().equals(expected)
                    || deviceDataPath(entry.file).equals(expected);
            case MediaStore.MediaColumns.DISPLAY_NAME ->
                entry.displayName != null && entry.displayName.equals(expected);
            case MediaStore.MediaColumns.MIME_TYPE ->
                entry.mimeType != null && entry.mimeType.equals(expected);
            case MediaStore.MediaColumns.RELATIVE_PATH ->
                entry.relativePath != null && entry.relativePath.equals(expected);
            case MediaStore.MediaColumns.TITLE ->
                stripExtension(entry.displayName).equals(expected);
            case MediaStore.MediaColumns.OWNER_PACKAGE_NAME -> {
              String owner = visibleOwner(entry);
              yield owner != null && owner.equals(expected);
            }
            case MediaStore.MediaColumns.IS_PENDING ->
                String.valueOf(entry.pending ? 1 : 0).equals(expected);
            default ->
                throw new IllegalArgumentException(
                    "Unsupported MediaStore selection column '" + col + "' in: " + selection);
          };
      if (!matched) return false;
    }
    return true;
  }

  private static void addRow(MatrixCursor cursor, String[] cols, Entry entry) {
    long size = entry.file.exists() ? entry.file.length() : 0L;
    long modified =
        entry.file.exists() && entry.file.lastModified() > 0
            ? entry.file.lastModified() / 1000L
            : entry.dateModifiedSeconds;
    Object[] row = new Object[cols.length];
    for (int i = 0; i < cols.length; i++) {
      row[i] =
          switch (cols[i]) {
            case MediaStore.MediaColumns._ID -> entry.id;
            case MediaStore.MediaColumns.DATA -> deviceDataPath(entry.file);
            case MediaStore.MediaColumns.DISPLAY_NAME -> entry.displayName;
            case MediaStore.MediaColumns.MIME_TYPE -> entry.mimeType;
            case MediaStore.MediaColumns.SIZE -> size;
            case MediaStore.MediaColumns.DATE_ADDED -> entry.dateAddedSeconds;
            case MediaStore.MediaColumns.DATE_MODIFIED -> modified;
            case MediaStore.MediaColumns.DATE_TAKEN -> entry.dateTakenMillis;
            case MediaStore.MediaColumns.RELATIVE_PATH -> entry.relativePath;
            case MediaStore.MediaColumns.TITLE -> stripExtension(entry.displayName);
            case MediaStore.MediaColumns.OWNER_PACKAGE_NAME -> visibleOwner(entry);
            case MediaStore.MediaColumns.IS_PENDING -> entry.pending ? 1 : 0;
            default -> null;
          };
    }
    cursor.addRow(row);
  }

  private static long parseId(Uri uri) {
    try {
      return ContentUris.parseId(uri);
    } catch (NumberFormatException | UnsupportedOperationException e) {
      return -1;
    }
  }

  private static Uri collectionForMime(String mimeType) {
    String lower = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
    if (lower.startsWith("image/")) return MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    if (lower.startsWith("video/")) return MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
    if (lower.startsWith("audio/")) return MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
    return MediaStore.Files.getContentUri("external");
  }

  private static String defaultDirectory(Uri uri, String mimeType) {
    List<String> segments = uri.getPathSegments();
    if (segments.contains("images")) return Environment.DIRECTORY_PICTURES;
    if (segments.contains("video")) return Environment.DIRECTORY_MOVIES;
    if (segments.contains("audio")) return Environment.DIRECTORY_MUSIC;
    if (segments.contains("downloads")) return Environment.DIRECTORY_DOWNLOADS;
    String lower = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
    if (lower.startsWith("image/")) return Environment.DIRECTORY_PICTURES;
    if (lower.startsWith("video/")) return Environment.DIRECTORY_MOVIES;
    if (lower.startsWith("audio/")) return Environment.DIRECTORY_MUSIC;
    return Environment.DIRECTORY_DOWNLOADS;
  }

  private static String relativePathOf(File file) {
    File root = DocumentsStore.root();
    if (root == null || file.getParentFile() == null) return "";
    String base = root.getAbsoluteFile().toPath().normalize().toString();
    String parent = file.getParentFile().getAbsoluteFile().toPath().normalize().toString();
    if (parent.equals(base)) return "";
    if (parent.startsWith(base + File.separator)) {
      return parent.substring(base.length() + 1) + "/";
    }
    return "";
  }

  private static String stripExtension(String name) {
    int dot = name.lastIndexOf('.');
    return dot > 0 ? name.substring(0, dot) : name;
  }

  // -----------------------------------------------------------------------------------------------
  // The index the device's apps share

  /**
   * Runs [op] on the index: for an app alone, on this process's; on a device of several apps, on
   * the shared file's, read under its lock and, when [write], written back before the lock is let
   * go, so each call sees the others' last change.
   */
  private static <T> T index(boolean write, Supplier<T> op) {
    Path file = shared;
    if (file == null) return op.get();
    synchronized (MediaStoreProvider.class) {
      try {
        Files.createDirectories(file.getParent());
        try (FileChannel channel =
                FileChannel.open(
                    file,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
            FileLock lock = channel.lock()) {
          load(channel);
          T result = op.get();
          if (write) save(channel);
          return result;
        }
      } catch (IOException | JSONException e) {
        throw new IllegalStateException("the device's MediaStore index " + file + ": " + e, e);
      }
    }
  }

  private static void load(FileChannel channel) throws IOException, JSONException {
    ByteBuffer bytes = ByteBuffer.allocate((int) channel.size());
    channel.position(0);
    while (bytes.hasRemaining() && channel.read(bytes) >= 0) {}
    BY_ID.clear();
    BY_PATH.clear();
    if (bytes.position() == 0) return;
    JSONObject json = new JSONObject(new String(bytes.array(), 0, bytes.position(), StandardCharsets.UTF_8));
    NEXT_ID.set(json.getLong("next"));
    JSONArray items = json.getJSONArray("items");
    for (int i = 0; i < items.length(); i++) {
      JSONObject item = items.getJSONObject(i);
      Entry entry =
          new Entry(
              item.getLong("id"),
              Uri.parse(item.getString("uri")),
              new File(item.getString("file")),
              Protocol.string(item, "displayName"),
              Protocol.string(item, "mimeType"),
              Protocol.string(item, "relativePath"),
              item.getLong("dateAdded") * 1000L,
              item.getLong("dateTaken"));
      entry.dateModifiedSeconds = item.getLong("dateModified");
      entry.owner = Protocol.string(item, "owner");
      entry.pending = item.optBoolean("pending");
      JSONObject grants = item.optJSONObject("grants");
      if (grants != null) {
        for (java.util.Iterator<String> it = grants.keys(); it.hasNext(); ) {
          String pkg = it.next();
          entry.grants.put(pkg, grants.getInt(pkg));
        }
      }
      BY_ID.put(entry.id, entry);
      BY_PATH.put(entry.file.getAbsolutePath(), entry);
    }
  }

  private static void save(FileChannel channel) throws IOException, JSONException {
    JSONArray items = new JSONArray();
    for (Entry entry : BY_ID.values()) {
      items.put(
          new JSONObject()
              .put("id", entry.id)
              .put("uri", entry.uri.toString())
              .put("file", entry.file.getAbsolutePath())
              .put("displayName", entry.displayName)
              .put("mimeType", entry.mimeType)
              .put("relativePath", entry.relativePath)
              .put("dateAdded", entry.dateAddedSeconds)
              .put("dateModified", entry.dateModifiedSeconds)
              .put("dateTaken", entry.dateTakenMillis)
              .put("owner", entry.owner)
              .put("pending", entry.pending)
              .put("grants", new JSONObject(entry.grants)));
    }
    byte[] bytes =
        new JSONObject()
            .put("next", NEXT_ID.get())
            .put("items", items)
            .toString()
            .getBytes(StandardCharsets.UTF_8);
    channel.truncate(0);
    channel.position(0);
    ByteBuffer buffer = ByteBuffer.wrap(bytes);
    while (buffer.hasRemaining()) channel.write(buffer);
    channel.force(false);
  }
}
