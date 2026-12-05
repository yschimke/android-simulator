package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.phenotype.GmsPhenotype;
import java.lang.reflect.Field;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;

/**
 * Robolectric shadow for {@code com.google.android.gms.phenotype.PhenotypeFlag} (opt-in via {@code
 * --enable-plugin gms-phenotype}).
 *
 * <p>Intercepts {@code get()} to record observed flag reads and return simulator overrides from
 * {@link GmsPhenotype} when present, falling back to the real {@code PhenotypeFlag} implementation
 * otherwise.
 */
@Implements(className = ShadowPhenotypeFlag.PHENOTYPE_FLAG_CLASS, isInAndroidSdk = false)
public class ShadowPhenotypeFlag {

  public static final String PHENOTYPE_FLAG_CLASS =
      "com.google.android.gms.phenotype.PhenotypeFlag";

  @RealObject private Object realFlag;

  @Implementation
  protected Object get() {
    GmsPhenotype store = GmsPhenotype.current();
    if (store != null && realFlag != null) {
      String key = readStringField(realFlag, "name", "zzb", "key");
      String pkg = readPackageFromFactory(realFlag);
      if (key != null && !key.isEmpty()) {
        if (store.hasOverride(pkg, key)) {
          Object override = store.lookup(pkg, key);
          return coerceToDefaultType(override, readObjectField(realFlag, "defaultValue", "zzc"));
        }
        store.recordObserved(pkg, key);
      }
    }
    return Shadow.directlyOn(realFlag, PHENOTYPE_FLAG_CLASS, "get");
  }

  private static String readStringField(Object obj, String... names) {
    Object v = readObjectField(obj, names);
    return v instanceof String s ? s : null;
  }

  private static Object readObjectField(Object obj, String... names) {
    for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
      for (String name : names) {
        try {
          Field f = c.getDeclaredField(name);
          f.setAccessible(true);
          Object val = f.get(obj);
          if (val != null) return val;
        } catch (NoSuchFieldException | IllegalAccessException ignored) {
          // Try next candidate field name.
        }
      }
    }
    return null;
  }

  private static String readPackageFromFactory(Object flag) {
    Object factory = readObjectField(flag, "factory", "zza");
    if (factory == null) return GmsPhenotype.WILDCARD_PACKAGE;
    Object uri = readObjectField(factory, "contentProviderUri", "zzb");
    if (uri != null) {
      String s = uri.toString();
      int slash = s.lastIndexOf('/');
      if (slash >= 0 && slash < s.length() - 1) return s.substring(slash + 1);
    }
    return GmsPhenotype.WILDCARD_PACKAGE;
  }

  private static Object coerceToDefaultType(Object override, Object defaultVal) {
    if (override == null || defaultVal == null) return override;
    if (defaultVal instanceof Boolean) return GmsPhenotype.asBoolean(override, (Boolean) defaultVal);
    if (defaultVal instanceof Long && override instanceof Number n) return n.longValue();
    if (defaultVal instanceof Integer && override instanceof Number n) return n.intValue();
    if (defaultVal instanceof Double && override instanceof Number n) return n.doubleValue();
    if (defaultVal instanceof String) return String.valueOf(override);
    return override;
  }
}
