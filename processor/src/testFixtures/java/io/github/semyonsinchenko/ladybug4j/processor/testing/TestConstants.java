package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.binder.ConstantEvaluator;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.processor.ConstantExpressionEvaluator;

/**
 * The binder's list-constant evaluator for tests that bind without a database: the production
 * {@link ConstantExpressionEvaluator} under a fresh standalone governor per evaluation, closed
 * before the call returns.
 */
public final class TestConstants {

  private TestConstants() {}

  public static ConstantEvaluator evaluator() {
    return (constant, pool) -> {
      try (ConstantExpressionEvaluator evaluator =
          new ConstantExpressionEvaluator(
              () -> new MemoryGovernor(1L << 30, new MemoryMetrics()))) {
        return evaluator.evaluate(constant, pool);
      }
    };
  }
}
