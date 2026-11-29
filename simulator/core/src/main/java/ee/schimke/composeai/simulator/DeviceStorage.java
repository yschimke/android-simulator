package ee.schimke.composeai.simulator;

import android.app.Application;
import android.os.Binder;
import android.os.Environment;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Process;
import android.os.UserHandle;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import java.io.File;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.shadows.ShadowServiceManager;
import org.robolectric.shadows.StorageVolumeBuilder;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The device's storage service ({@code mount}, {@code IStorageManager}), as on a device with one
 * primary internal volume: the private volume {@code /data} holds the apps' data directories, and
 * the emulated volume over it is the shared storage ({@code /sdcard}). Both have the internal
 * storage's UUID, {@code StorageManager.UUID_DEFAULT}.
 *
 * <p>Robolectric's own {@code mount} binder answers every call with null, so {@code
 * StorageManager.getUuidForPath} fails on the null {@code getVolumes()} array. With this one
 * registered, {@code StorageManager}'s own code runs unchanged: {@code getUuidForPath} finds the
 * volume a path is on, and throws {@code FileNotFoundException} for a path on none. Robolectric
 * also shadows {@code StorageManager}'s volume list ({@code getStorageVolumes}, {@code
 * getStorageVolume(File)}, {@code getVolumeList}); {@code SimulatorShadowStorageManager} answers
 * those from this service's {@code getVolumeList}, as the platform does.
 *
 * <p>The volumes' paths are read on each call, so the {@code /sdcard} a device's apps share
 * ({@link DevicePeers#shareStorage}) is the one reported.
 */
public final class DeviceStorage {

  private static final String SERVICE = "mount";
  private static final String DESCRIPTOR = "android.os.storage.IStorageManager";

  /** {@code StorageStatsService.DEFAULT_QUOTA}: an app's cache quota, 64 MiB. */
  static final long DEFAULT_CACHE_QUOTA = 64L << 20;

  private static volatile Application app;

  private DeviceStorage() {}

  /** Before {@code Application.onCreate()}: before the app's first {@code StorageManager}. */
  public static void install(Application application) {
    app = application;
    Class<? extends IInterface> type = storageManagerInterface();
    Binder binder = new Binder();
    IInterface service =
        (IInterface)
            Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] {type}, new Handler(binder));
    binder.attachInterface(service, DESCRIPTOR);
    ShadowServiceManager.addBinderService(SERVICE, type, service);
  }

  @SuppressWarnings("unchecked")
  private static Class<? extends IInterface> storageManagerInterface() {
    try {
      return (Class<? extends IInterface>)
          Class.forName(DESCRIPTOR, false, StorageVolume.class.getClassLoader());
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The {@code IStorageManager} the app's {@code StorageManager} holds, from {@code
   * ServiceManager}: the one {@link #install} registered, or Robolectric's.
   */
  static Object service() {
    IBinder binder =
        ReflectionHelpers.callStaticMethod(
            ReflectionHelpers.loadClass(
                StorageVolume.class.getClassLoader(), "android.os.ServiceManager"),
            "getService",
            ClassParameter.from(String.class, SERVICE));
    return binder == null ? null : binder.queryLocalInterface(DESCRIPTOR);
  }

  /**
   * {@code IStorageManager.getVolumeList(uid, packageName, flags)} of the {@code mount} service, as
   * {@code StorageManager.getVolumeList(userId, flags)} asks it; empty when the service answers
   * nothing (Robolectric's own).
   */
  public static StorageVolume[] volumeList(int flags) {
    Object service = service();
    if (service == null) return new StorageVolume[0];
    String pkg = app != null ? app.getPackageName() : null;
    try {
      Method method =
          service.getClass().getMethod("getVolumeList", int.class, String.class, int.class);
      StorageVolume[] volumes =
          (StorageVolume[]) method.invoke(service, Process.myUid(), pkg, flags);
      return volumes == null ? new StorageVolume[0] : volumes;
    } catch (ReflectiveOperationException e) {
      return new StorageVolume[0];
    }
  }

  // -----------------------------------------------------------------------------------------------
  // The service

  /** The private internal volume, {@code /data}: where the apps' data directories are. */
  static File dataRoot() {
    return Environment.getDataDirectory();
  }

  /** The shared storage, {@code /sdcard} ({@code /storage/emulated/0}). */
  static File sharedRoot() {
    return Environment.getExternalStorageDirectory();
  }

  /**
   * Every directory the shared storage is at: {@link #sharedRoot}, and the root of its public
   * directories ({@code Environment.getExternalStoragePublicDirectory}), which the apps' own
   * external directories ({@code Android/data/<package>}) are under too. On a device, and in a
   * simulator whose apps share a {@code /sdcard} ({@link DevicePeers#shareStorage}), they are one
   * directory; Robolectric alone keeps them in two.
   */
  public static List<File> sharedRoots() {
    List<File> roots = new ArrayList<>();
    roots.add(canonical(sharedRoot()));
    File publicRoot = canonical(Environment.getExternalStoragePublicDirectory(""));
    if (!roots.contains(publicRoot)) roots.add(publicRoot);
    return roots;
  }

  /**
   * {@code getVolumes(flags)}: the private internal volume over each root an app's data is under,
   * and the emulated primary volume, mounted, with no filesystem UUID (the internal storage's).
   */
  static Object[] volumes() {
    Class<?> volumeInfo =
        ReflectionHelpers.loadClass(
            StorageVolume.class.getClassLoader(), "android.os.storage.VolumeInfo");
    List<Object> out = new ArrayList<>();
    int index = 0;
    for (File root : privateRoots()) {
      String id =
          index++ == 0
              ? ReflectionHelpers.getStaticField(volumeInfo, "ID_PRIVATE_INTERNAL")
              // The same volume, where Robolectric keeps the app's data directory.
              : "private:" + index;
      out.add(volume(volumeInfo, id, "TYPE_PRIVATE", root, 0));
    }
    String emulated = ReflectionHelpers.getStaticField(volumeInfo, "ID_EMULATED_INTERNAL");
    int user = userId();
    index = 0;
    for (File root : sharedRoots()) {
      out.add(
          index++ == 0
              ? volume(
                  volumeInfo,
                  emulated + ";" + user,
                  "TYPE_EMULATED",
                  root,
                  flag(volumeInfo, "MOUNT_FLAG_PRIMARY") | visible(volumeInfo))
              // The same volume, where Robolectric keeps the apps' external directories.
              : volume(volumeInfo, emulated + ";" + user + ":" + index, "TYPE_EMULATED", root, 0));
    }
    for (RemovableVolumes.Volume removable : RemovableVolumes.mounted()) {
      // A public volume (a USB drive), as vold names one: public:<major>,<minor>.
      Object volume =
          volume(volumeInfo, "public:8," + (16 * index++), "TYPE_PUBLIC", removable.dir, visible(volumeInfo));
      ReflectionHelpers.setField(volume, "fsUuid", removable.uuid);
      ReflectionHelpers.setField(volume, "fsLabel", removable.label);
      out.add(volume);
    }
    Object[] array = (Object[]) Array.newInstance(volumeInfo, out.size());
    return out.toArray(array);
  }

  /**
   * The private volume's roots: {@code Environment.getDataDirectory()}, and the app's data
   * directory where Robolectric keeps it outside that (a {@code /data} the host does not have).
   * On a device the one {@code /data} holds both.
   */
  static List<File> privateRoots() {
    List<File> roots = new ArrayList<>();
    roots.add(canonical(dataRoot()));
    if (app != null && app.getApplicationInfo().dataDir != null) {
      File dataDir = canonical(new File(app.getApplicationInfo().dataDir));
      if (!under(dataDir, roots.get(0))) roots.add(dataDir);
    }
    return roots;
  }

  /**
   * {@code getVolumeList(uid, packageName, flags)}: the primary shared storage, then each removable
   * volume mounted ({@link RemovableVolumes}): removable, not emulated, mounted, described by its
   * label, {@code getUuid()} its filesystem UUID.
   */
  static StorageVolume[] volumeList() {
    File root = sharedRoot();
    UserHandle owner = UserHandle.getUserHandleForUid(Process.myUid());
    StorageVolume primary =
        new StorageVolumeBuilder(
                "emulated;" + userId(),
                root,
                "Internal shared storage",
                owner,
                Environment.MEDIA_MOUNTED)
            .setIsPrimary(true)
            .setIsEmulated(true)
            .setIsRemovable(false)
            .setAllowMassStorage(false)
            .setMaxFileSize(0)
            .setInternalPath(root)
            // No filesystem UUID: the internal storage (getUuid() null).
            .setFsUuid(null)
            .build();
    // StorageVolumeBuilder gives a volume random UUIDs; the internal storage's is UUID_DEFAULT.
    try {
      ReflectionHelpers.setField(primary, "mUuid", StorageManager.UUID_DEFAULT);
    } catch (RuntimeException e) {
      // Before Android 12, getStorageUuid() reads the filesystem UUID (null: UUID_DEFAULT).
    }
    List<StorageVolume> volumes = new ArrayList<>();
    volumes.add(primary);
    int index = 1;
    for (RemovableVolumes.Volume removable : RemovableVolumes.mounted()) {
      volumes.add(
          new StorageVolumeBuilder(
                  "public:8," + (16 * index++),
                  removable.dir,
                  removable.label,
                  owner,
                  Environment.MEDIA_MOUNTED)
              .setIsPrimary(false)
              .setIsEmulated(false)
              .setIsRemovable(true)
              .setAllowMassStorage(false)
              .setMaxFileSize(0)
              .setInternalPath(removable.dir)
              // A FAT volume's UUID: getUuid() reports it, and the documents provider's root id.
              .setFsUuid(removable.uuid)
              .build());
    }
    return volumes.toArray(new StorageVolume[0]);
  }

  private static Object volume(Class<?> volumeInfo, String id, String type, File path, int flags) {
    Object volume =
        ReflectionHelpers.callConstructor(
            volumeInfo,
            ClassParameter.from(String.class, id),
            ClassParameter.from(int.class, ReflectionHelpers.getStaticField(volumeInfo, type)),
            ClassParameter.from(
                ReflectionHelpers.loadClass(
                    volumeInfo.getClassLoader(), "android.os.storage.DiskInfo"),
                null),
            ClassParameter.from(String.class, null));
    String absolute = path.getAbsolutePath();
    ReflectionHelpers.setField(volume, "path", absolute);
    ReflectionHelpers.setField(volume, "internalPath", absolute);
    ReflectionHelpers.setField(volume, "fsUuid", null);
    ReflectionHelpers.setField(
        volume, "state", (int) ReflectionHelpers.getStaticField(volumeInfo, "STATE_MOUNTED"));
    ReflectionHelpers.setField(volume, "mountFlags", flags);
    return volume;
  }

  /** {@code UserHandle.getUserId(Process.myUid())}: the app's user, 0 for the owner. */
  private static int userId() {
    return Process.myUid() / 100000;
  }

  private static int flag(Class<?> volumeInfo, String name) {
    try {
      return ReflectionHelpers.getStaticField(volumeInfo, name);
    } catch (RuntimeException e) {
      return 0;
    }
  }

  /** Visible to apps: {@code MOUNT_FLAG_VISIBLE}, split in two on newer SDKs. */
  private static int visible(Class<?> volumeInfo) {
    return flag(volumeInfo, "MOUNT_FLAG_VISIBLE")
        | flag(volumeInfo, "MOUNT_FLAG_VISIBLE_FOR_READ")
        | flag(volumeInfo, "MOUNT_FLAG_VISIBLE_FOR_WRITE");
  }

  /** The bytes in the app's cache directories, internal and external. */
  static long cacheSize() {
    if (app == null) return 0;
    long size = size(app.getCacheDir()) + size(app.getCodeCacheDir());
    File external = app.getExternalCacheDir();
    return external == null ? size : size + size(external);
  }

  private static long size(File file) {
    if (file == null) return 0;
    if (file.isFile()) return file.length();
    long size = 0;
    File[] children = file.listFiles();
    if (children != null) {
      for (File child : children) size += size(child);
    }
    return size;
  }

  private static File canonical(File file) {
    try {
      return file.getCanonicalFile();
    } catch (java.io.IOException e) {
      return file.getAbsoluteFile();
    }
  }

  private static boolean under(File file, File root) {
    for (File f = file; f != null; f = f.getParentFile()) {
      if (f.equals(root)) return true;
    }
    return false;
  }

  /**
   * {@code IStorageManager}: the volumes, and a default answer (an empty array, zero, false or
   * null) to everything else, as Robolectric's binder answers.
   */
  private static final class Handler implements InvocationHandler {
    private final Binder binder;

    Handler(Binder binder) {
      this.binder = binder;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
      switch (method.getName()) {
        case "asBinder":
          return binder;
        case "getVolumes":
          return volumes();
        case "getVolumeList":
          return volumeList();
        case "getAllocatableBytes":
          // (volumeUuid, flags, callingPackage): the space free on the host's disk under it.
          return internal((String) args[0]).getUsableSpace();
        case "allocateBytes":
          {
            // (volumeUuid, bytes, flags, callingPackage): there is nothing to clear to make room.
            File root = internal((String) args[0]);
            long bytes = (long) args[1];
            if (bytes > root.getUsableSpace()) {
              throw parcelable(
                  new java.io.IOException(
                      "Failed to allocate " + bytes + " bytes; only " + root.getUsableSpace()
                          + " available"));
            }
            return null;
          }
        case "getCacheQuotaBytes":
          // (volumeUuid, uid): StorageStatsService's default quota, before it has measured usage.
          internal((String) args[0]);
          return DEFAULT_CACHE_QUOTA;
        case "getCacheSizeBytes":
          // (volumeUuid, uid): what the app's cache directories hold.
          internal((String) args[0]);
          return cacheSize();
        case "getPrimaryStorageUuid":
          // StorageManager.UUID_PRIVATE_INTERNAL: the internal storage.
          return null;
        case "equals":
          return proxy == args[0];
        case "hashCode":
          return System.identityHashCode(proxy);
        case "toString":
          return "DeviceStorage[" + DESCRIPTOR + "]";
        default:
          return defaultValue(method.getReturnType());
      }
    }

    /**
     * The internal volume's root for [volumeUuid], as {@code StorageManagerService} finds a
     * volume's path: null ({@code UUID_PRIVATE_INTERNAL}) and {@code "primary_physical"} are the
     * internal storage; any other is a volume this device does not have.
     */
    private static File internal(String volumeUuid) {
      RemovableVolumes.Volume removable = RemovableVolumes.byUuid(volumeUuid);
      if (removable != null) return removable.dir;
      if (volumeUuid == null || volumeUuid.equals("primary_physical")) {
        // The last root is the one on the host's disk: Robolectric's /data is not there.
        List<File> roots = privateRoots();
        return roots.get(roots.size() - 1);
      }
      throw parcelable(
          new java.io.FileNotFoundException(
              "Failed to find storage device for UUID " + volumeUuid));
    }

    /**
     * How a system service's checked exception reaches the app: in a {@code ParcelableException},
     * which {@code StorageManager} rethrows as the {@code IOException} it carries.
     */
    private static RuntimeException parcelable(java.io.IOException e) {
      @SuppressWarnings("unchecked")
      Class<? extends RuntimeException> type =
          (Class<? extends RuntimeException>)
              ReflectionHelpers.loadClass(
                  StorageVolume.class.getClassLoader(), "android.os.ParcelableException");
      return ReflectionHelpers.callConstructor(type, ClassParameter.from(Throwable.class, e));
    }

    private static Object defaultValue(Class<?> type) {
      if (type.isArray()) return Array.newInstance(type.getComponentType(), 0);
      if (type == boolean.class) return false;
      if (type == int.class) return 0;
      if (type == long.class) return 0L;
      if (type == short.class) return (short) 0;
      if (type == byte.class) return (byte) 0;
      if (type == char.class) return (char) 0;
      if (type == float.class) return 0f;
      if (type == double.class) return 0d;
      return null;
    }
  }
}
