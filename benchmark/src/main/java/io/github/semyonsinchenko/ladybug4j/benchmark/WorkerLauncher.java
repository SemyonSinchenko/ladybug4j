package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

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
   * @param spawnedEpochNanos the wall-clock time just before the worker started, in nanoseconds
   *     since the epoch; the controller subtracts it from the worker's {@code openEpochNanos}
   * @param spawnToExitNanos the wall time from just before the worker started until it ended or,
   *     when it timed out, until it was stopped
   */
  record Ended(boolean timedOut, int exitCode, long spawnedEpochNanos, long spawnToExitNanos) {

    /** The current wall-clock time in nanoseconds since the epoch. */
    static long epochNanos() {
      Instant now = Instant.now();
      return now.getEpochSecond() * 1_000_000_000L + now.getNano();
    }
  }

  /**
   * Runs the worker whose {@link WorkerSpec} or {@link LoadSpec} JSON is in {@code specFile}; the
   * worker writes its outcome to {@code outcomeFile} and its output to {@code logFile}. Returns
   * after the worker ended or, once {@code timeout} passed, after it was stopped.
   */
  Ended launch(Path specFile, Path outcomeFile, Path logFile, Duration timeout) throws IOException;
}
