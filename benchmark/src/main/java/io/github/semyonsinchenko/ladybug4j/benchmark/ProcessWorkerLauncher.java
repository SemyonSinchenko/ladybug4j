package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Starts each worker as its own process and waits for it with the fork timeout, stopping it
 * forcibly once the timeout passed (design D3 of change 102). The worker command is {@code
 * <command> --spec <file> --out <file>}, with standard output and error captured in the log file.
 */
final class ProcessWorkerLauncher implements WorkerLauncher {

  /** The published required JVM options of the engine, one per line. */
  static final String JVM_OPTIONS_RESOURCE = "io/github/semyonsinchenko/ladybug4j/main/jvm-options";

  /** How long a forcibly stopped worker may take to exit. */
  private static final Duration STOP_WAIT = Duration.ofSeconds(30);

  /** How long {@code sync} or {@code sudo -n tee} of {@link #dropPageCache} may take. */
  static final Duration COMMAND_WAIT = Duration.ofSeconds(120);

  private final List<String> command;

  /**
   * A launcher of {@code command}, which must be the running JDK's {@code java}, optionally after
   * {@code taskset -c <list>}: the only programs the process-start gate allows it to start.
   *
   * @throws IllegalArgumentException for any other program
   */
  ProcessWorkerLauncher(List<String> command) {
    int program = 0;
    if (command.size() >= 3 && command.get(0).equals("taskset") && command.get(1).equals("-c")) {
      CpuList.validate(command.get(2));
      program = 3;
    }
    if (command.size() <= program || !command.get(program).equals(runningJava())) {
      throw new IllegalArgumentException(
          "a worker command must start the running JDK's java, got " + command);
    }
    this.command = List.copyOf(command);
  }

  /** The {@code java} executable of the running JDK. */
  static String runningJava() {
    return Path.of(System.getProperty("java.home"), "bin", "java").toString();
  }

  /**
   * The launcher of runner workers: this JVM's {@code java} with the engine's required options and
   * {@code jvmArgs}, on this JVM's class path, prefixed by {@code taskset -c <cpus>} when {@code
   * cpus} is not null.
   */
  static ProcessWorkerLauncher forRunner(String cpus, List<String> jvmOptions) {
    List<String> command = new ArrayList<>();
    if (cpus != null) {
      command.addAll(List.of("taskset", "-c", cpus));
    }
    command.add(runningJava());
    command.addAll(jvmOptions);
    command.addAll(
        List.of(
            "-cp",
            System.getProperty("java.class.path"),
            BenchmarkRunner.class.getName(),
            "worker"));
    return new ProcessWorkerLauncher(command);
  }

  /** The engine's required JVM options followed by {@code extra}, as every worker gets them. */
  static List<String> workerJvmOptions(List<String> extra) {
    List<String> options = new ArrayList<>();
    try (InputStream in =
        ProcessWorkerLauncher.class.getClassLoader().getResourceAsStream(JVM_OPTIONS_RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException("the class path has no " + JVM_OPTIONS_RESOURCE);
      }
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        if (!line.isBlank()) {
          options.add(line.strip());
        }
      }
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
    options.addAll(extra);
    return options;
  }

  @Override
  public Ended launch(Path specFile, Path outcomeFile, Path logFile, Duration timeout)
      throws IOException {
    List<String> full = new ArrayList<>(command);
    full.addAll(List.of("--spec", specFile.toString(), "--out", outcomeFile.toString()));
    ProcessBuilder builder =
        new ProcessBuilder(full).redirectErrorStream(true).redirectOutput(logFile.toFile());
    long spawnedEpoch = Ended.epochNanos();
    long spawned = System.nanoTime();
    Process process = builder.start();
    try {
      if (process.waitFor(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
        return new Ended(false, process.exitValue(), spawnedEpoch, System.nanoTime() - spawned);
      }
      stop(process);
      return new Ended(true, -1, spawnedEpoch, System.nanoTime() - spawned);
    } catch (InterruptedException interrupted) {
      stop(process);
      Thread.currentThread().interrupt();
      throw new IOException("interrupted while waiting for a worker", interrupted);
    }
  }

  private static void stop(Process process) throws IOException {
    process.descendants().forEach(ProcessHandle::destroyForcibly);
    process.destroyForcibly();
    try {
      if (!process.waitFor(STOP_WAIT.toNanos(), TimeUnit.NANOSECONDS)) {
        throw new IOException("a stopped worker did not exit within " + STOP_WAIT);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted while stopping a worker", interrupted);
    }
  }

  /**
   * Writes cached file data to disk with {@code sync}, then empties the page cache by writing
   * {@code 3} to {@code dropCaches} ({@code /proc/sys/vm/drop_caches} outside tests): directly, or,
   * when that write is refused and {@code sudo} is true, through {@code sudo -n tee}, which never
   * asks for a password. Each program runs under {@link #COMMAND_WAIT}.
   *
   * @throws IOException naming the step that failed
   */
  static void dropPageCache(Path dropCaches, boolean sudo) throws IOException {
    Process sync =
        new ProcessBuilder("sync")
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    awaitSuccess(sync, "sync");
    try {
      Files.writeString(dropCaches, "3\n", StandardCharsets.US_ASCII);
      return;
    } catch (IOException direct) {
      if (!sudo) {
        throw new IOException("writing " + dropCaches + " failed: " + direct, direct);
      }
    }
    Process tee =
        new ProcessBuilder("sudo", "-n", "tee", dropCaches.toString())
            .redirectErrorStream(true)
            .start();
    try (OutputStream input = tee.getOutputStream()) {
      input.write("3\n".getBytes(StandardCharsets.US_ASCII));
    }
    awaitSuccess(tee, "sudo -n tee " + dropCaches);
  }

  /**
   * Waits up to {@link #COMMAND_WAIT} for {@code process}; fails with its output unless it exited
   * with code 0.
   */
  private static void awaitSuccess(Process process, String label) throws IOException {
    try {
      if (!process.waitFor(COMMAND_WAIT.toNanos(), TimeUnit.NANOSECONDS)) {
        process.destroyForcibly();
        throw new IOException(label + " did not finish within " + COMMAND_WAIT);
      }
    } catch (InterruptedException interrupted) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IOException("interrupted while waiting for " + label, interrupted);
    }
    if (process.exitValue() != 0) {
      // The process has exited, so its short output is complete and reading it cannot block.
      String output =
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
      throw new IOException(
          label
              + " exited with code "
              + process.exitValue()
              + (output.isEmpty() ? "" : ": " + output));
    }
  }

  /**
   * Checks that {@code taskset -c <cpus> true} succeeds within a timeout.
   *
   * @throws IllegalArgumentException explaining that pinning is unavailable, or for a malformed
   *     list
   */
  static void probePinning(String cpus) {
    CpuList.validate(cpus);
    Process process;
    try {
      process =
          new ProcessBuilder("taskset", "-c", cpus, "true")
              .redirectErrorStream(true)
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .start();
    } catch (IOException failure) {
      throw new IllegalArgumentException(
          "--cpus " + cpus + ": CPU pinning is unavailable because taskset cannot be started");
    }
    try {
      if (!process.waitFor(10, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        throw new IllegalArgumentException(
            "--cpus " + cpus + ": CPU pinning is unavailable because taskset did not finish");
      }
    } catch (InterruptedException interrupted) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IllegalArgumentException("--cpus " + cpus + ": interrupted while checking pinning");
    }
    if (process.exitValue() != 0) {
      throw new IllegalArgumentException(
          "--cpus " + cpus + ": CPU pinning is unavailable; this machine cannot run on these CPUs");
    }
  }
}
