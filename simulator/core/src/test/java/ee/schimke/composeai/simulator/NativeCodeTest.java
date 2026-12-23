package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class NativeCodeTest {
  @Test
  public void findsAWrappedLinkErrorAndExplainsIt() {
    UnsatisfiedLinkError link = new UnsatisfiedLinkError("no androidx.graphics.path");
    RuntimeException wrapped = new RuntimeException("activity start", link);
    assertSame(link, NativeCode.find(wrapped));
    String message = NativeCode.explain(link);
    assertTrue(message.contains("androidx.graphics.path"));
    assertTrue(message.contains("bionic"));
    assertNull(NativeCode.find(new RuntimeException("other")));
    assertTrue(!message.contains("React Native"));
  }

  @Test
  public void namesTheFrameworkWhoseEngineFailedToLoad() {
    String message =
        NativeCode.explain(
            new UnsatisfiedLinkError("couldn't find DSO to load: libreactnative.so"));
    assertTrue(message, message.contains("This is a React Native app"));
    assertTrue(message, message.contains("own x86_64 libraries"));
    String flutter =
        NativeCode.explain(
            new UnsatisfiedLinkError("no flutter in java.library.path: \"flutter\""));
    assertTrue(flutter, flutter.contains("This is a Flutter app"));
    assertTrue(flutter, flutter.contains("SIMULATOR_FLUTTER.md"));
    assertSame("Flutter", NativeCode.framework("no flutter in java.library.path: \"flutter\""));
    assertSame("Unity", NativeCode.framework("dlopen failed: libunity.so"));
    assertNull(NativeCode.framework("no sqlcipher in java.library.path"));
    assertNull(NativeCode.framework(null));
  }
}
