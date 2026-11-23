package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;

/**
 * The vector capacity of test executions whose sources script their own batches. Those sources
 * write batches of up to {@link Limits#DEFAULT_VECTOR_CAPACITY} rows (2 047, 2 048 and other tail
 * cases of the native default), so such an execution runs at the default capacity of the test JVM
 * ({@link ExecutionOptions#DEFAULT_VECTOR_CAPACITY}, which the {@code capacityTest} task changes)
 * but never below {@link Limits#DEFAULT_VECTOR_CAPACITY}: at a smaller capacity the scripted
 * batches would not fit, and at a larger one they exercise the wider chunks.
 */
public final class ScriptedCapacity {

  private ScriptedCapacity() {}

  /** The vector capacity of a scripted execution. */
  public static int rows() {
    return Math.max(ExecutionOptions.DEFAULT_VECTOR_CAPACITY, Limits.DEFAULT_VECTOR_CAPACITY);
  }

  /** {@code options} at least at {@link Limits#DEFAULT_VECTOR_CAPACITY}. */
  public static ExecutionOptions fit(ExecutionOptions options) {
    return options.vectorCapacity() >= Limits.DEFAULT_VECTOR_CAPACITY
        ? options
        : options.withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY);
  }
}
