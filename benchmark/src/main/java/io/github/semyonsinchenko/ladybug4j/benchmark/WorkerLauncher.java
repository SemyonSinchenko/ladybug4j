package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Runs one worker for a written spec file and waits for it (design D3 of change 102). The runner
 * forks a fresh JVM per worker; tests run workers in process.
 */
interface WorkerLauncher {

  /**
   * How a worker ended.
   *
   * @param timedOut whether the worker exceeded its timeout and was stopped
   * @param exitCode the worker's exit code; meaningless when it timed out
   */
  record Ended(boolean timedOut, int exitCode) {}

  /**
   * Runs the worker of {@code spec}, whose JSON is in {@code specFile}; the worker writes its
   * outcome to {@code outcomeFile} and its output to {@code logFile}. Returns after the worker
   * ended or, once {@code timeout} passed, after it was stopped.
   */
  Ended launch(WorkerSpec spec, Path specFile, Path outcomeFile, Path logFile, Duration timeout)
      throws IOException;
}
