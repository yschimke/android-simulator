package ee.schimke.composeai.simulator.plugin;

/**
 * Builder passed to {@link SimulatorPlugin#configureSandbox(SandboxContribution,
 * PluginEnvironment)} before the Android sandbox class loader is created.
 *
 * <p>Prefer registering shadows by class name via {@link #addShadow(String, String)} so the shadow
 * class and any Android/app classes it references are loaded only inside the sandbox.
 */
public interface SandboxContribution {

  /**
   * Registers a Robolectric shadow class for {@code targetClassName} and instruments {@code
   * targetClassName} so calls into it dispatch to {@code shadowClassName}.
   */
  default SandboxContribution addShadow(String targetClassName, String shadowClassName) {
    return addShadow(targetClassName, shadowClassName, true);
  }

  /**
   * Registers a Robolectric shadow class for {@code targetClassName}.
   *
   * @param targetClassName binary class name of the class being shadowed
   * @param shadowClassName binary class name of the {@code @Implements} shadow class
   * @param instrumentTarget whether to also add {@code targetClassName} to the sandbox's
   *     instrumented classes (set {@code false} for classes already covered by an instrumented
   *     package such as {@code android.})
   */
  SandboxContribution addShadow(
      String targetClassName, String shadowClassName, boolean instrumentTarget);

  /**
   * Registers an annotated Robolectric shadow class directly (reading {@code @Implements} metadata
   * such as {@code minSdk}, {@code maxSdk}, or {@code shadowPicker}). Only use when loading {@code
   * shadowClass} outside the sandbox does not pull in uninstrumented Android framework classes.
   */
  SandboxContribution addShadowClass(Class<?> shadowClass);

  /** Adds a single class to be bytecode-instrumented by the sandbox. */
  SandboxContribution addInstrumentedClass(String className);

  /** Adds a package prefix (for example, {@code "com.example.sdk."}) to instrument. */
  SandboxContribution addInstrumentedPackage(String packagePrefix);

  /** Prevents the sandbox class loader from acquiring a specific class from its parent. */
  SandboxContribution doNotAcquireClass(String className);

  /** Prevents the sandbox class loader from acquiring classes under {@code packagePrefix}. */
  SandboxContribution doNotAcquirePackage(String packagePrefix);

  /** Prevents the sandbox from bytecode-instrumenting a specific class. */
  SandboxContribution doNotInstrumentClass(String className);

  /** Prevents the sandbox from bytecode-instrumenting classes under {@code packagePrefix}. */
  SandboxContribution doNotInstrumentPackage(String packagePrefix);
}
