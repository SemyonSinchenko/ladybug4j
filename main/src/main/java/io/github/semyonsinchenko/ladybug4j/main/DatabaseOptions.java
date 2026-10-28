package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;

/**
 * The options of an opened read-only database: the execution limits every query uses, the native
 * memory limit of one query's governor, and the code generation settings.
 *
 * <p>Native counterpart: the {@code SystemConfig} of {@code src/include/main/db_config.h} ({@code
 * maxNumThreads}, {@code bufferPoolSize}).
 *
 * @param execution worker count and finite query and join timeouts
 * @param queryMemoryLimitBytes the hard limit of each query's memory governor
 * @param codegen when and how expression-stage regions are compiled
 */
public record DatabaseOptions(
    ExecutionOptions execution, long queryMemoryLimitBytes, CodegenOptions codegen) {

  /** Four GiB: the default per-query native memory limit. */
  public static final long DEFAULT_QUERY_MEMORY_LIMIT = Limits.DEFAULT_QUERY_MEMORY_BYTES;

  public DatabaseOptions {
    if (execution == null || codegen == null) {
      throw new IllegalArgumentException("execution and codegen options are required");
    }
    if (queryMemoryLimitBytes <= 0) {
      throw new IllegalArgumentException(
          "queryMemoryLimitBytes must be positive: " + queryMemoryLimitBytes);
    }
  }

  /** The default execution options, memory limit, and eager code generation. */
  public static DatabaseOptions defaults() {
    return new DatabaseOptions(
        ExecutionOptions.defaults(), DEFAULT_QUERY_MEMORY_LIMIT, CodegenOptions.defaults());
  }

  /** These options with {@code execution}. */
  public DatabaseOptions withExecution(ExecutionOptions execution) {
    return new DatabaseOptions(execution, queryMemoryLimitBytes, codegen);
  }

  /** These options with {@code codegen}. */
  public DatabaseOptions withCodegen(CodegenOptions codegen) {
    return new DatabaseOptions(execution, queryMemoryLimitBytes, codegen);
  }
}
