package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
import org.robolectric.annotation.Implements;
import org.robolectric.internal.bytecode.InstrumentationConfiguration;
import org.robolectric.internal.bytecode.ShadowMap;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Discovers, filters, and orders {@link SimulatorPlugin} implementations via {@link ServiceLoader}
 * and translates their {@link SandboxContribution}s into Robolectric instrumentation and shadow
 * registrations.
 *
 * <p>Safe to use both outside the Android sandbox (in {@link SimulatorSandbox}) and inside the
 * sandbox (in {@link SimulatorPluginHost}).
 */
final class SimulatorPlugins {

  /** Comma-separated list of plugin IDs disabled for this simulator JVM. */
  static final String DISABLE_PROPERTY = "composeai.simulator.disablePlugins";

  /** Comma-separated list of opt-in plugin IDs explicitly enabled for this simulator JVM. */
  static final String ENABLE_PROPERTY = "composeai.simulator.enablePlugins";

  private SimulatorPlugins() {}

  /** Adapts a {@link SystemImageProfile} and API level to {@link PluginEnvironment}. */
  static PluginEnvironment environment(SystemImageProfile profile, int apiLevel) {
    return environment(profile, apiLevel, System::getProperty);
  }

  static PluginEnvironment environment(
      SystemImageProfile profile,
      int apiLevel,
      java.util.function.UnaryOperator<String> properties) {
    Objects.requireNonNull(profile, "profile");
    Objects.requireNonNull(properties, "properties");
    return new PluginEnvironment() {
      @Override
      public String imageProfile() {
        return profile.id;
      }

      @Override
      public int apiLevel() {
        return apiLevel;
      }

      @Override
      public boolean supports(SimulatorCapability capability) {
        return profile.supports(toImageCapability(capability), apiLevel);
      }

      @Override
      public String property(String key) {
        return properties.apply(key);
      }
    };
  }

  static SystemImageProfile.Capability toImageCapability(SimulatorCapability capability) {
    switch (capability) {
      case GMS:
        return SystemImageProfile.Capability.GMS;
      case PLAY_STORE:
        return SystemImageProfile.Capability.PLAY_STORE;
      case ATD:
        return SystemImageProfile.Capability.ATD;
      case CREDENTIAL_MANAGER_PLATFORM:
        return SystemImageProfile.Capability.CREDENTIAL_MANAGER_PLATFORM;
      case HEALTH_CONNECT_PLATFORM:
        return SystemImageProfile.Capability.HEALTH_CONNECT_PLATFORM;
      case HEALTH_CONNECT_PLAY_APP:
        return SystemImageProfile.Capability.HEALTH_CONNECT_PLAY_APP;
      case PHOTO_PICKER:
        return SystemImageProfile.Capability.PHOTO_PICKER;
      case PER_APP_LANGUAGE:
        return SystemImageProfile.Capability.PER_APP_LANGUAGE;
      case DYNAMIC_COLOR:
        return SystemImageProfile.Capability.DYNAMIC_COLOR;
      default:
        throw new IllegalArgumentException("unknown capability: " + capability);
    }
  }

  /** Parses comma-separated plugin IDs from {@link #DISABLE_PROPERTY}. */
  static Set<String> disabledIds(String raw) {
    if (raw == null || raw.isBlank()) return Collections.emptySet();
    Set<String> ids = new HashSet<>();
    for (String part : raw.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) ids.add(trimmed);
    }
    return Collections.unmodifiableSet(ids);
  }

  /**
   * Discovers enabled {@link SimulatorPlugin} providers on {@code classLoader}, sorted
   * deterministically by {@code (order(), id())}.
   */
  static List<SimulatorPlugin> discover(ClassLoader classLoader, PluginEnvironment env) {
    List<SimulatorPlugin> loaded = new ArrayList<>();
    for (SimulatorPlugin plugin : ServiceLoader.load(SimulatorPlugin.class, classLoader)) {
      loaded.add(plugin);
    }
    return select(loaded, env);
  }

  /**
   * Validates, deduplicates (by implementation class), filters by disabled IDs and {@link
   * SimulatorPlugin#isEnabled(PluginEnvironment)}, and sorts {@code candidates} deterministically.
   */
  static List<SimulatorPlugin> select(List<SimulatorPlugin> candidates, PluginEnvironment env) {
    Set<String> disabled = disabledIds(env.property(DISABLE_PROPERTY));
    Set<String> seenClasses = new HashSet<>();
    Map<String, String> seenIds = new HashMap<>();
    List<SimulatorPlugin> active = new ArrayList<>();
    for (SimulatorPlugin plugin : candidates) {
      if (plugin == null) continue;
      String className = plugin.getClass().getName();
      if (!seenClasses.add(className)) continue;
      String id = plugin.id();
      if (id == null || id.isBlank()) {
        throw new IllegalStateException(
            "SimulatorPlugin " + className + " returned a blank id()");
      }
      if (disabled.contains(id)) continue;
      String previous = seenIds.putIfAbsent(id, className);
      if (previous != null) {
        throw new IllegalStateException(
            "Duplicate SimulatorPlugin id \""
                + id
                + "\": "
                + previous
                + " and "
                + className);
      }
      if (plugin.isEnabled(env)) {
        active.add(plugin);
      }
    }
    active.sort(Comparator.comparingInt(SimulatorPlugin::order).thenComparing(SimulatorPlugin::id));
    return Collections.unmodifiableList(active);
  }

  /** Collects sandbox shadow and instrumentation rules from all enabled {@code plugins}. */
  static SandboxContributions collectSandbox(
      List<SimulatorPlugin> plugins, PluginEnvironment env) {
    SandboxContributions contributions = new SandboxContributions();
    for (SimulatorPlugin plugin : plugins) {
      plugin.configureSandbox(contributions, env);
    }
    return contributions;
  }

  /** One shadow registration declared by a plugin. */
  static final class ShadowBinding {
    final String targetClassName;
    final String shadowClassName;
    final boolean instrumentTarget;

    ShadowBinding(String targetClassName, String shadowClassName, boolean instrumentTarget) {
      this.targetClassName = requireNonBlank(targetClassName, "targetClassName");
      this.shadowClassName = requireNonBlank(shadowClassName, "shadowClassName");
      this.instrumentTarget = instrumentTarget;
    }
  }

  /** Aggregated sandbox contributions collected before creating the Robolectric sandbox. */
  static final class SandboxContributions implements SandboxContribution {
    final List<ShadowBinding> shadows = new ArrayList<>();
    final List<Class<?>> shadowClasses = new ArrayList<>();
    final Set<String> instrumentedClasses = new LinkedHashSet<>();
    final Set<String> instrumentedPackages = new LinkedHashSet<>();
    final Set<String> doNotAcquireClasses = new LinkedHashSet<>();
    final Set<String> doNotAcquirePackages = new LinkedHashSet<>();
    final Set<String> doNotInstrumentClasses = new LinkedHashSet<>();
    final Set<String> doNotInstrumentPackages = new LinkedHashSet<>();

    @Override
    public SandboxContribution addShadow(
        String targetClassName, String shadowClassName, boolean instrumentTarget) {
      shadows.add(new ShadowBinding(targetClassName, shadowClassName, instrumentTarget));
      if (instrumentTarget) instrumentedClasses.add(targetClassName);
      return this;
    }

    @Override
    public SandboxContribution addShadowClass(Class<?> shadowClass) {
      Objects.requireNonNull(shadowClass, "shadowClass");
      shadowClasses.add(shadowClass);
      Implements impl = shadowClass.getAnnotation(Implements.class);
      if (impl != null) {
        if (!impl.className().isEmpty()) {
          instrumentedClasses.add(impl.className());
        } else if (impl.value() != void.class && !isDefaultInstrumented(impl.value().getName())) {
          instrumentedClasses.add(impl.value().getName());
        }
      }
      return this;
    }

    @Override
    public SandboxContribution addInstrumentedClass(String className) {
      instrumentedClasses.add(requireNonBlank(className, "className"));
      return this;
    }

    @Override
    public SandboxContribution addInstrumentedPackage(String packagePrefix) {
      instrumentedPackages.add(requireNonBlank(packagePrefix, "packagePrefix"));
      return this;
    }

    @Override
    public SandboxContribution doNotAcquireClass(String className) {
      doNotAcquireClasses.add(requireNonBlank(className, "className"));
      return this;
    }

    @Override
    public SandboxContribution doNotAcquirePackage(String packagePrefix) {
      doNotAcquirePackages.add(requireNonBlank(packagePrefix, "packagePrefix"));
      return this;
    }

    @Override
    public SandboxContribution doNotInstrumentClass(String className) {
      doNotInstrumentClasses.add(requireNonBlank(className, "className"));
      return this;
    }

    @Override
    public SandboxContribution doNotInstrumentPackage(String packagePrefix) {
      doNotInstrumentPackages.add(requireNonBlank(packagePrefix, "packagePrefix"));
      return this;
    }

    void applyInstrumentation(InstrumentationConfiguration.Builder builder) {
      for (String cls : instrumentedClasses) builder.addInstrumentedClass(cls);
      for (String pkg : instrumentedPackages) builder.addInstrumentedPackage(pkg);
      for (String cls : doNotAcquireClasses) builder.doNotAcquireClass(cls);
      for (String pkg : doNotAcquirePackages) builder.doNotAcquirePackage(pkg);
      for (String cls : doNotInstrumentClasses) builder.doNotInstrumentClass(cls);
      for (String pkg : doNotInstrumentPackages) builder.doNotInstrumentPackage(pkg);
    }

    void applyShadows(ShadowMap.Builder shadowMap) {
      for (ShadowBinding binding : shadows) {
        ReflectionHelpers.callInstanceMethod(
            shadowMap,
            "addShadowClass",
            ClassParameter.from(String.class, binding.targetClassName),
            ClassParameter.from(String.class, binding.shadowClassName),
            ClassParameter.from(boolean.class, false));
      }
      for (Class<?> shadowClass : shadowClasses) {
        shadowMap.addShadowClasses(shadowClass);
      }
    }

    private static boolean isDefaultInstrumented(String className) {
      return className.startsWith("android.")
          || className.startsWith("dalvik.")
          || className.startsWith("libcore.")
          || className.startsWith("com.android.internal.");
    }
  }

  private static String requireNonBlank(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
