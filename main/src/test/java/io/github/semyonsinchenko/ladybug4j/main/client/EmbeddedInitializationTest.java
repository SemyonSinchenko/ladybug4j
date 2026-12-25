package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.main.Launcher;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.ConsoleHandler;
import java.util.logging.Handler;
import java.util.logging.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/**
 * {@link ClientSession#initializeEmbedded} in forked JVMs, because it changes process-wide logging
 * and standard streams. Each child reports on its original standard output, so any other text the
 * child writes to its standard streams shows up as an unexpected line.
 */
class EmbeddedInitializationTest {

  /** The forked JVM: runs one scenario on the log directory {@code args[1]}. */
  public static final class Child {

    private static final PrintStream REPORT =
        new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);

    public static void main(String[] args) {
      String directory = args[1];
      switch (args[0]) {
        case "info" -> {
          report("VERSION " + ClientSession.initializeEmbedded(directory, "INFO"));
          System.Logger engine = System.getLogger("io.github.semyonsinchenko.ladybug4j.probe");
          engine.log(System.Logger.Level.INFO, "engine-info-marker");
          engine.log(System.Logger.Level.DEBUG, "engine-debug-marker");
        }
        case "streams" -> {
          ClientSession.initializeEmbedded(directory, "INFO");
          System.out.println("stdout-marker");
          System.err.println("stderr-marker");
        }
        case "validation" -> {
          try {
            ClientSession.initializeEmbedded(directory, "INFO");
            report("INITIALIZED");
          } catch (ClientException failure) {
            report("CODE " + failure.code());
            report("MESSAGE " + failure.getMessage());
          }
          report("CONSOLE " + rootHandlersAreConsole());
        }
        case "repeat" -> {
          ClientSession.initializeEmbedded(directory, "INFO");
          report("SAME " + ClientSession.initializeEmbedded(directory, "INFO"));
          try {
            ClientSession.initializeEmbedded(directory, "DEBUG");
            report("REINITIALIZED");
          } catch (ClientException failure) {
            report("CODE " + failure.code());
            report("MESSAGE " + failure.getMessage());
          }
          System.getLogger("io.github.semyonsinchenko.ladybug4j.probe")
              .log(System.Logger.Level.DEBUG, "debug-after-repeat");
        }
        case "unusable" -> {
          try {
            ClientSession.initializeEmbedded(directory, "INFO");
            report("INITIALIZED");
          } catch (ClientException failure) {
            report("CODE " + failure.code());
            report("MESSAGE " + failure.getMessage());
          }
          report("CONSOLE " + rootHandlersAreConsole());
        }
        case "library" -> {
          ClientSession.initializeEmbedded(directory, "WARNING");
          LoggerFactory.getLogger("org.apache.arrow.probe").warn("slf4j-warning-marker");
          LoggerFactory.getLogger("org.apache.arrow.probe").info("slf4j-info-marker");
        }
        case "level" -> {
          try {
            ClientSession.initializeEmbedded(directory, "TRACE");
            report("INITIALIZED");
          } catch (ClientException failure) {
            report("CODE " + failure.code());
            report("MESSAGE " + failure.getMessage());
          }
        }
        default -> throw new IllegalArgumentException(args[0]);
      }
      report("DONE");
    }

    private static boolean rootHandlersAreConsole() {
      Handler[] handlers = LogManager.getLogManager().getLogger("").getHandlers();
      return handlers.length == 1 && handlers[0] instanceof ConsoleHandler;
    }

    private static void report(String line) {
      REPORT.println("REPORT " + line);
    }
  }

  /** The child's report lines, after checking that it wrote nothing else. */
  private static List<String> run(String scenario, Path directory) throws Exception {
    return run(scenario, directory, ForkedJvm.requiredOptions());
  }

  private static List<String> run(String scenario, Path directory, List<String> jvmOptions)
      throws Exception {
    ForkedJvm.Outcome child =
        ForkedJvm.run(
            Child.class, jvmOptions, List.of(), List.of(scenario, directory.toString()), 60);
    assertEquals(0, child.exitValue(), child.output());
    List<String> report = new ArrayList<>();
    for (String line : child.output().split("\n")) {
      if (line.startsWith("REPORT ")) {
        report.add(line.substring("REPORT ".length()));
      } else {
        // The java launcher prints this before any Java code runs; a Python launcher captures it.
        assertTrue(
            line.isEmpty() || line.equals("WARNING: Using incubator modules: jdk.incubator.vector"),
            "unexpected child output line: " + line + "\n" + child.output());
      }
    }
    assertEquals("DONE", report.getLast(), child.output());
    return report;
  }

  private static String read(Path file) throws Exception {
    return Files.readString(file, StandardCharsets.UTF_8);
  }

  @Test
  @Timeout(90)
  void initializationConfiguresLogging(@TempDir Path scratch) throws Exception {
    Path directory = scratch.resolve("logs");
    List<String> report = run("info", directory);
    assertEquals("VERSION " + Launcher.version(), report.getFirst());
    String log = read(directory.resolve(EmbeddedInitialization.ENGINE_LOG));
    assertTrue(log.contains("INFO io.github.semyonsinchenko.ladybug4j.probe - engine-info-marker"));
    assertFalse(log.contains("engine-debug-marker"), log);
  }

  @Test
  @Timeout(90)
  void standardStreamsAreRedirected(@TempDir Path scratch) throws Exception {
    run("streams", scratch);
    assertEquals("stdout-marker\n", read(scratch.resolve(EmbeddedInitialization.STDOUT_LOG)));
    assertEquals("stderr-marker\n", read(scratch.resolve(EmbeddedInitialization.STDERR_LOG)));
  }

  @Test
  @Timeout(90)
  void aMissingJvmOptionFailsWithTheStartupCodeAndLeavesLoggingUnchanged(@TempDir Path scratch)
      throws Exception {
    List<String> options = new ArrayList<>(ForkedJvm.requiredOptions());
    String nativeAccess = "--enable-native-access=ALL-UNNAMED";
    assertTrue(options.remove(nativeAccess), options.toString());
    Path directory = scratch.resolve("logs");
    List<String> report = run("validation", directory, options);
    assertEquals("CODE " + ClientErrorCodes.STARTUP, report.get(0));
    assertTrue(report.get(1).contains(nativeAccess), report.get(1));
    assertEquals("CONSOLE true", report.get(2));
    assertFalse(Files.exists(directory), "no log directory is created");
  }

  @Test
  @Timeout(90)
  void aRepeatedInitializationWithOtherArgumentsFailsAndKeepsTheFirst(@TempDir Path scratch)
      throws Exception {
    List<String> report = run("repeat", scratch);
    assertEquals("SAME " + Launcher.version(), report.get(0));
    assertEquals("CODE " + ClientErrorCodes.INVALID_STATE, report.get(1));
    assertTrue(report.get(2).contains("level INFO") && report.get(2).contains("level DEBUG"));
    assertFalse(read(scratch.resolve(EmbeddedInitialization.ENGINE_LOG)).contains("debug-after"));
  }

  @Test
  @Timeout(90)
  void anUnusableLogDirectoryFailsNamingIt(@TempDir Path scratch) throws Exception {
    Path file = Files.writeString(scratch.resolve("a-file"), "x");
    Path directory = file.resolve("logs");
    List<String> report = run("unusable", directory);
    assertEquals("CODE " + ClientErrorCodes.INVALID_ARGUMENT, report.get(0));
    assertTrue(report.get(1).contains(directory.toString()), report.get(1));
    assertEquals("CONSOLE true", report.get(2));
  }

  @Test
  @Timeout(90)
  void libraryLoggingFollowsTheLevel(@TempDir Path scratch) throws Exception {
    run("library", scratch);
    String log = read(scratch.resolve(EmbeddedInitialization.ENGINE_LOG));
    assertTrue(log.contains("WARNING org.apache.arrow.probe - slf4j-warning-marker"), log);
    assertFalse(log.contains("slf4j-info-marker"), log);
    assertFalse(log.contains("SLF4J"), log);
  }

  @Test
  @Timeout(90)
  void anUnknownLevelFails(@TempDir Path scratch) throws Exception {
    List<String> report = run("level", scratch);
    assertEquals("CODE " + ClientErrorCodes.INVALID_ARGUMENT, report.get(0));
    assertTrue(report.get(1).contains("TRACE"), report.get(1));
  }
}
