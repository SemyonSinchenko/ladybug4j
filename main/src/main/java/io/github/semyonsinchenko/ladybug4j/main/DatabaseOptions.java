package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;

/**
 * The options of an opened read-only database: the execution limits every query uses and the native
 * memory limit of one query's governor.
 *
 * <p>Native counterpart: the {@code SystemConfig} of {@code src/include/main/db_config.h} ({@code
 * maxNumThreads}, {@code bufferPoolSize}).
 *
 * @param execution worker count and finite query and join timeouts
 * @param queryMemoryLimitBytes the hard limit of each query's memory governor
 */
public record DatabaseOptions(ExecutionOptions execution, long queryMemoryLimitBytes) {

  /** Four GiB: the default per-query native memory limit. */
  public static final long DEFAULT_QUERY_MEMORY_LIMIT = 4L << 30;

  public DatabaseOptions {
    if (execution == null) {
      throw new IllegalArgumentException("execution");
    }
    if (queryMemoryLimitBytes <= 0) {
      throw new IllegalArgumentException(
          "queryMemoryLimitBytes must be positive: " + queryMemoryLimitBytes);
    }
  }

  /** The default execution options and memory limit. */
  public static DatabaseOptions defaults() {
    return new DatabaseOptions(ExecutionOptions.defaults(), DEFAULT_QUERY_MEMORY_LIMIT);
  }
}
