package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Removable storage the device has mounted: a USB drive (or the storage of a device that presents
 * itself as one, as some headphones and cameras do) plugged in through {@link UsbSim}. Each is a
 * public volume with a filesystem UUID ({@code 1A2B-3C4D}), a label the system shows ("SWIM PRO"),
 * and a host directory standing in for the filesystem.
 *
 * <p>{@link DeviceStorage} lists them as the storage service does, so {@code
 * StorageManager.getStorageVolumes()} has them (removable, mounted, {@code getUuid()} the UUID);
 * {@link DocumentsStore} serves each as a root of the external storage provider, with document ids
 * {@code <uuid>:<path>}, as Android's does. Plain Java, so the registry is tested without a
 * sandbox.
 */
public final class RemovableVolumes {

  /** One mounted volume. */
  public static final class Volume {
    public final String uuid;
    public final String label;
    public final File dir;

    Volume(String uuid, String label, File dir) {
      this.uuid = uuid;
      this.label = label;
      this.dir = dir;
    }
  }

  private static final Map<String, Volume> mounted = new LinkedHashMap<>();

  private RemovableVolumes() {}

  /**
   * Mounts [dir] as the volume [uuid] labelled [label]: created if missing. A UUID is the
   * {@code XXXX-XXXX} of a FAT volume, upper case, as Android reports it.
   */
  public static synchronized Volume mount(String uuid, String label, File dir) throws IOException {
    String id = normalize(uuid);
    if (id.equals(DocumentIds.ROOT)) throw new IllegalArgumentException("primary is the internal storage");
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
    Volume volume = new Volume(id, label == null || label.isEmpty() ? id : label, canonical(dir));
    mounted.put(id, volume);
    return volume;
  }

  /** Unmounts the volume [uuid]; the one unmounted, or null when it was not mounted. */
  public static synchronized Volume unmount(String uuid) {
    return mounted.remove(normalize(uuid));
  }

  public static synchronized List<Volume> mounted() {
    return new ArrayList<>(mounted.values());
  }

  /** The mounted volume [uuid], or null. */
  public static synchronized Volume byUuid(String uuid) {
    return uuid == null ? null : mounted.get(normalize(uuid));
  }

  /** The mounted volume whose directory holds [file], or null. */
  public static synchronized Volume containing(File file) {
    File target = canonical(file);
    for (Volume volume : mounted.values()) {
      for (File f = target; f != null; f = f.getParentFile()) {
        if (f.equals(volume.dir)) return volume;
      }
    }
    return null;
  }

  /**
   * The host file behind a device path on a mounted volume, {@code /storage/<uuid>/…}, where
   * Android mounts it: null when [path] is not on one. The app's own APIs ({@code
   * StorageVolume.getDirectory()}) report the host directory, as they do for the shared storage;
   * this is for the device paths the control channel's {@code files} and {@code shell} commands are
   * given ({@code /storage/1A2B-3C4D/Music/a.mp3}). A {@code ..} that climbs out of the volume is
   * refused.
   */
  public static File devicePath(String path) {
    String prefix = "/storage/";
    if (!path.startsWith(prefix)) return null;
    String rest = path.substring(prefix.length());
    int slash = rest.indexOf('/');
    Volume volume = byUuid(slash < 0 ? rest : rest.substring(0, slash));
    if (volume == null) return null;
    Path base = volume.dir.toPath().toAbsolutePath().normalize();
    Path resolved = slash < 0 ? base : base.resolve(rest.substring(slash + 1)).normalize();
    if (!resolved.startsWith(base)) {
      throw new IllegalArgumentException(path + " climbs out of " + base);
    }
    return resolved.toFile();
  }

  /** A fresh FAT-style UUID ({@code 1A2B-3C4D}) from [seed], stable for the same seed. */
  public static String uuidFor(String seed) {
    int hash = seed.hashCode();
    return String.format(Locale.ROOT, "%04X-%04X", (hash >>> 16) & 0xFFFF, hash & 0xFFFF);
  }

  static synchronized void reset() {
    mounted.clear();
  }

  private static String normalize(String uuid) {
    return uuid.trim().toUpperCase(Locale.ROOT);
  }

  private static File canonical(File file) {
    try {
      return file.getCanonicalFile();
    } catch (IOException e) {
      return file.getAbsoluteFile();
    }
  }
}
