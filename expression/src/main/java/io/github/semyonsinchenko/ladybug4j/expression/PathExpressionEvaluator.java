package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import java.util.List;

/**
 * Native {@code PathExpressionEvaluator} ({@code src/expression_evaluator/path_evaluator.cpp}),
 * evaluator family {@link EvaluatorFamily#PATH} (change 114, design D6): assembles a named path
 * from its segment children in pattern order, node values, fixed relationship values and recursive
 * relationship values, through the one {@code PATH_PACK} definition. Each element's fields are
 * matched by name into the path's field order, with null for a field its segment lacks; a path
 * without relationships holds only its first node.
 *
 * <p>The evaluator is the function evaluator over the {@code PATH_PACK} kernel: it shares that
 * evaluator's result-state rule and its reuse of one result vector, with both element domains,
 * across batches under the governor.
 */
public final class PathExpressionEvaluator {

  private PathExpressionEvaluator() {}

  /**
   * Creates the evaluator of {@code description} over already created {@code children}, which it
   * then owns; on failure the caller still owns and closes them.
   *
   * @throws IllegalArgumentException for a description that is not a path value of its segments
   */
  static ExpressionEvaluator create(
      ExpressionDescription.Function description,
      List<ExpressionEvaluator> children,
      MemoryGovernor governor,
      MemoryScope scope) {
    if (description.kernel().implementation() != ScalarImplementation.PATH_PACK
        || description.type() != LogicalTypeId.RECURSIVE_REL) {
      throw new IllegalArgumentException(
          "not a path value: " + description.source().renderedText());
    }
    return FunctionExpressionEvaluator.create(description, children, governor, scope);
  }
}
