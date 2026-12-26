package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import java.util.List;

/**
 * Native {@code PatternExpressionEvaluator} ({@code
 * src/include/expression_evaluator/pattern_evaluator.h}), evaluator family {@link
 * EvaluatorFamily#NODE_REL}: assembles a node or relationship value from its field children ({@code
 * _ID}, {@code _LABEL}, properties for a node; {@code _SRC}, {@code _DST}, {@code _LABEL}, {@code
 * _ID}, properties for a relationship) through the one {@code PATTERN_PACK} definition. The value
 * is null exactly where {@code _ID} is null.
 *
 * <p>The evaluator is the function evaluator over the {@code PATTERN_PACK} kernel: it shares that
 * evaluator's result-state rule (one unflat child state, flat children broadcast) and its reuse of
 * one result vector, with every field child, across batches under the governor. Native references
 * its child vectors; here every field is copied once into the value, without per-row objects.
 */
public final class PatternExpressionEvaluator {

  private PatternExpressionEvaluator() {}

  /**
   * Creates the evaluator of {@code description} over already created {@code children}, which it
   * then owns; on failure the caller still owns and closes them.
   *
   * @throws IllegalArgumentException for a description that is not a complete node or relationship
   *     value of its children
   */
  static ExpressionEvaluator create(
      ExpressionDescription.Function description,
      List<ExpressionEvaluator> children,
      MemoryGovernor governor,
      MemoryScope scope) {
    LogicalTypeId type = description.type();
    if (description.kernel().implementation() != ScalarImplementation.PATTERN_PACK
        || (type != LogicalTypeId.NODE && type != LogicalTypeId.REL)) {
      throw new IllegalArgumentException(
          "not a node or relationship value: " + description.source().renderedText());
    }
    return FunctionExpressionEvaluator.create(description, children, governor, scope);
  }
}
