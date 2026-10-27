package io.github.semyonsinchenko.ladybug4j.processor;

import java.time.Duration;

/**
 * Execution limits: the worker count of every task and the finite timeouts every wait uses.
 *
 * <p>Native counterpart: the {@code threads} and {@code timeout} client settings. Every {@code
 * Future.get}, termination wait, and queue poll uses {@code queryTimeout} or {@code joinTimeout};
 * there is no unbounded wait.
 *
 * @param maxThreads the number of workers per task, and the native {@code maxNumThreads} morsel
 *     planning input
 * @param queryTimeout the deadline of one execution, measured from its start
 * @param joinTimeout how long a worker may take to stop after cancellation before the execution
 *     fails with {@link ExecutionTimeoutException}
 */
public record ExecutionOptions(int maxThreads, Duration queryTimeout, Duration joinTimeout) {

  /** Ten minutes: the default execution deadline. */
  public static final Duration DEFAULT_QUERY_TIMEOUT = Duration.ofMinutes(10);

  /** Thirty seconds: the default stop deadline after cancellation. */
  public static final Duration DEFAULT_JOIN_TIMEOUT = Duration.ofSeconds(30);

  public ExecutionOptions {
    if (maxThreads < 1) {
      throw new IllegalArgumentException("maxThreads must be positive: " + maxThreads);
    }
    if (queryTimeout == null || queryTimeout.isNegative() || queryTimeout.isZero()) {
      throw new IllegalArgumentException("queryTimeout must be positive: " + queryTimeout);
    }
    if (joinTimeout == null || joinTimeout.isNegative() || joinTimeout.isZero()) {
      throw new IllegalArgumentException("joinTimeout must be positive: " + joinTimeout);
    }
  }

  /** The defaults: available processors, ten minutes, and thirty seconds. */
  public static ExecutionOptions defaults() {
    return withThreads(Runtime.getRuntime().availableProcessors());
  }

  /** The default timeouts with {@code maxThreads} workers. */
  public static ExecutionOptions withThreads(int maxThreads) {
    return new ExecutionOptions(maxThreads, DEFAULT_QUERY_TIMEOUT, DEFAULT_JOIN_TIMEOUT);
  }
}
