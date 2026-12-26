package io.github.semyonsinchenko.ladybug4j.main.client;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The one sanctioned way a check test starts a process: a child of the running JDK's own {@code
 * java}, with the published required JVM options and this test's class path, under a bounded wait.
 * It is for scenarios only a fresh JVM can show, such as an exit with live exports or a JNI library
 * that was never loaded; it never starts a native oracle. The native-process gate allows {@code
 * ProcessBuilder.start} only in {@link #run}.
 */
final class ForkedJvm {

  private static final String OPTIONS = "io/github/semyonsinchenko/ladybug4j/main/jvm-options";

  /** The exit value and the combined output of a child JVM. */
  record Outcome(int exitValue, String output) {}

  private ForkedJvm() {}

  /**
   * Runs {@code mainClass} with {@code systemProperties} ({@code -Dname=value} forms) and {@code
   * args} in a child JVM with the required options and the java.nio opening of the Arrow Java
   * consumer, and waits at most {@code timeoutSeconds}; a child that does not end in time is killed
   * and fails the call.
   */
  static Outcome run(
      Class<?> mainClass, List<String> systemProperties, List<String> args, long timeoutSeconds)
      throws IOException, InterruptedException {
    List<String> options = new ArrayList<>(requiredOptions());
    // Arrow Java, the children's consumer of the C Data export, wraps C structs as direct buffers.
    options.add("--add-opens=java.base/java.nio=ALL-UNNAMED");
    return run(mainClass, options, systemProperties, args, timeoutSeconds);
  }

  /** As {@link #run(Class, List, List, long)}, with {@code jvmOptions} instead of the required. */
  static Outcome run(
      Class<?> mainClass,
      List<String> jvmOptions,
      List<String> systemProperties,
      List<String> args,
      long timeoutSeconds)
      throws IOException, InterruptedException {
    List<String> command = new ArrayList<>();
    command.add(ProcessHandle.current().info().command().orElseThrow());
    command.addAll(jvmOptions);
    command.addAll(systemProperties);
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(mainClass.getName());
    command.addAll(args);
    Process child = new ProcessBuilder(command).redirectErrorStream(true).start();
    try (InputStream in = child.getInputStream()) {
      if (!child.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
        throw new AssertionError(
            "the child JVM of "
                + mainClass.getName()
                + " did not end within "
                + timeoutSeconds
                + " s");
      }
      return new Outcome(child.exitValue(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } finally {
      child.destroyForcibly();
    }
  }

  /** The published required JVM options, as a launcher reads them. */
  static List<String> requiredOptions() throws IOException {
    List<String> options = new ArrayList<>();
    try (InputStream in = ForkedJvm.class.getClassLoader().getResourceAsStream(OPTIONS)) {
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        if (!line.isBlank()) {
          options.add(line.strip());
        }
      }
    }
    return options;
  }
}
