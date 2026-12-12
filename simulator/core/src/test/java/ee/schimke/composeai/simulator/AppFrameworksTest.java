package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Set;
import org.junit.Test;

public final class AppFrameworksTest {

  /** A loader that has exactly [names], as stub classes, and nothing else of an app's. */
  private static ClassLoader having(String... names) {
    Set<String> has = Set.of(names);
    return new ClassLoader(AppFrameworksTest.class.getClassLoader()) {
      @Override
      protected Class<?> findClass(String name) throws ClassNotFoundException {
        if (has.contains(name)) return AppFrameworksTest.class; // any class stands in
        throw new ClassNotFoundException(name);
      }

      @Override
      protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (has.contains(name)) return findClass(name);
        return super.loadClass(name, resolve);
      }
    };
  }

  @Test
  public void aNativeAppHasNoFramework() {
    assertNull(AppFrameworks.detect(having()));
    assertNull(AppFrameworks.detect(having(), null));
  }

  @Test
  public void reactNativeIsItsBridgeAndFlutterItsEmbedding() {
    assertEquals(
        AppFrameworks.REACT_NATIVE,
        AppFrameworks.detect(having("com.facebook.react.bridge.ReactContext")));
    assertEquals(
        AppFrameworks.FLUTTER,
        AppFrameworks.detect(having("io.flutter.embedding.engine.FlutterEngine")));
  }
}
