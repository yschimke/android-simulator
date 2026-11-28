package ee.schimke.composeai.cli.simulator;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * The warm compiler's process ({@code WarmCompiler}): the project's own {@code
 * kotlin-compiler-embeddable} on its class path, kept running between reloads so each compile
 * after the first is a warm one. Plain Java on purpose: the class path is this class's jar and the
 * compiler's, and the compiler brings the Kotlin standard library it needs.
 *
 * <p>Each line on stdin names an argument file (one argument per line). The compiler runs with
 * those arguments, its messages go to {@code <file>.out}, and the answer is one line on stdout:
 * {@code EXIT <code>}, or {@code ERROR <message>} when the compiler itself failed.
 */
public final class KotlinCompileWorker {
  private KotlinCompileWorker() {}

  public static void main(String[] args) throws Exception {
    Class<?> compilerClass = Class.forName("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler");
    Method exec = compilerClass.getMethod("exec", PrintStream.class, String[].class);
    PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
    BufferedReader in =
        new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    String line;
    while ((line = in.readLine()) != null) {
      if (line.isBlank()) continue;
      Path argFile = Paths.get(line.trim());
      try {
        List<String> compilerArgs = Files.readAllLines(argFile, StandardCharsets.UTF_8);
        ByteArrayOutputStream messages = new ByteArrayOutputStream();
        Object exit;
        try (PrintStream stream = new PrintStream(messages, true, StandardCharsets.UTF_8)) {
          Object compiler = compilerClass.getDeclaredConstructor().newInstance();
          exit = exec.invoke(compiler, stream, compilerArgs.toArray(new String[0]));
        }
        Files.write(argFile.resolveSibling(argFile.getFileName() + ".out"), messages.toByteArray());
        out.println("EXIT " + exit);
      } catch (Throwable t) {
        Throwable cause = t instanceof java.lang.reflect.InvocationTargetException ? t.getCause() : t;
        out.println("ERROR " + String.valueOf(cause).replace('\n', ' '));
      }
    }
  }
}
