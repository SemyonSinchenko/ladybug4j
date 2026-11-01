package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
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
  public Ended launch(
      WorkerSpec spec, Path specFile, Path outcomeFile, Path logFile, Duration timeout)
      throws IOException {
    List<String> full = new ArrayList<>(command);
    full.addAll(List.of("--spec", specFile.toString(), "--out", outcomeFile.toString()));
    Process process =
        new ProcessBuilder(full).redirectErrorStream(true).redirectOutput(logFile.toFile()).start();
    try {
      if (process.waitFor(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
        return new Ended(false, process.exitValue());
      }
      stop(process);
      return new Ended(true, -1);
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
