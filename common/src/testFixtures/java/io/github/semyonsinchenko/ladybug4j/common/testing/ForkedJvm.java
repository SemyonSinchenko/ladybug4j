package io.github.semyonsinchenko.ladybug4j.common.testing;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A child of the running JDK's own {@code java} with this test's class path, under a bounded wait,
 * for the JIT guard tests of change 124.11 (design D6): compiler behaviour such as a recompilation
 * storm or a failed tier only shows in a fresh JVM. It never starts a native oracle; the
 * native-process gate allows {@code ProcessBuilder.start} here only in {@link #run}.
 */
public final class ForkedJvm {

  /** The exit value and the combined output of a child JVM. */
  public record Outcome(int exitValue, String output) {}

  private ForkedJvm() {}

  /**
   * Runs {@code mainClass} with {@code jvmOptions} and {@code args} in a child JVM and waits at
   * most {@code timeoutSeconds}; a child that does not end in time is killed and fails the call.
   * The output goes to a temporary file, so a child that writes much never blocks on a full pipe.
   */
  public static Outcome run(
      Class<?> mainClass, List<String> jvmOptions, List<String> args, long timeoutSeconds)
      throws IOException, InterruptedException {
    List<String> command = new ArrayList<>();
    command.add(ProcessHandle.current().info().command().orElseThrow());
    command.addAll(jvmOptions);
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(mainClass.getName());
    command.addAll(args);
    Path output = Files.createTempFile("ladybug4j-forked-jvm", ".log");
    Process child =
        new ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    try {
      if (!child.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
        throw new AssertionError(
            "the child JVM of "
                + mainClass.getName()
                + " did not end within "
                + timeoutSeconds
                + " s");
      }
      return new Outcome(child.exitValue(), Files.readString(output, StandardCharsets.UTF_8));
    } finally {
      child.destroyForcibly();
      Files.deleteIfExists(output);
    }
  }
}
