package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.annotation.Config;

/**
 * {@code VMStack} answers who called as ART does: {@code getStackClass1} the class of the method
 * that called the one asking, {@code getStackClass2} the class of that method's caller.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowVMStack.class})
public class SimulatorShadowVMStackTest {

  @Test
  public void theCallersCallerIsTheClassOfTheMethodThatCalledTheAsker() throws Throwable {
    assertSame(Middle.class, Middle.callAsker("getStackClass1"));
  }

  @Test
  public void theCallersCallersCallerIsTheClassAboveThat() throws Throwable {
    assertSame(SimulatorShadowVMStackTest.class, Middle.callAsker("getStackClass2"));
  }

  @Test
  public void theCallingClassLoaderIsTheCallersCallers() throws Throwable {
    assertSame(Middle.class.getClassLoader(), Middle.callAsker("getCallingClassLoader"));
  }

  @Test
  public void aLoggerFindsTheClassThatCreatedIt() throws Throwable {
    // Flogger's FluentLogger.forEnclosingClass(): the logger asks who called it.
    assertEquals(SimulatorShadowVMStackTest.class.getName(), Logger.forEnclosingClass().owner);
  }

  /** The class that asks VMStack: its caller is [Middle], and Middle's is the test. */
  static final class Asker {
    static Object ask(String method) throws Throwable {
      Class<?> vmStack = Class.forName("dalvik.system.VMStack");
      Class<?> returns = method.equals("getCallingClassLoader") ? ClassLoader.class : Class.class;
      MethodHandle handle =
          MethodHandles.publicLookup().findStatic(vmStack, method, MethodType.methodType(returns));
      return handle.invoke();
    }
  }

  static final class Middle {
    static Object callAsker(String method) throws Throwable {
      return Asker.ask(method);
    }
  }

  static final class Logger {
    final String owner;

    private Logger(String owner) {
      this.owner = owner;
    }

    static Logger forEnclosingClass() throws Throwable {
      // Asker is the logger's caller finder: two frames up from it is whoever called this.
      return new Logger(((Class<?>) Asker.ask("getStackClass2")).getName());
    }
  }
}
