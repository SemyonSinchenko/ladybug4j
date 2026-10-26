package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds a worker's evaluator tree from a shared {@link ExpressionDescription}: native {@code
 * ExpressionMapper::getEvaluator} followed by {@code init}. Children are created before their
 * parent, so a function sees its children's result states when it resolves its own.
 */
public final class ExpressionEvaluators {

  private ExpressionEvaluators() {}

  /**
   * Creates the evaluator of {@code description} over {@code inputChunks}, the caller's ordered
   * chunks that every {@link ExpressionDescription.Reference} position indexes. Owned result
   * buffers are allocated under {@code governor} and registered with {@code scope}. A placeholder
   * family anywhere in the tree fails before anything is allocated; any later failure closes every
   * evaluator created so far.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for a
   *     placeholder family, with {@code LBJ-expression-<family>}
   * @throws IllegalStateException for unflat inputs of two factorization domains, a planner
   *     invariant violation
   * @throws IllegalArgumentException for a reference to a missing input
   */
  public static ExpressionEvaluator create(
      ExpressionDescription description,
      List<DataChunk> inputChunks,
      MemoryGovernor governor,
      MemoryScope scope) {
    rejectPlaceholders(description);
    return build(description, inputChunks, governor, scope);
  }

  private static void rejectPlaceholders(ExpressionDescription description) {
    switch (description) {
      case ExpressionDescription.Unsupported unsupported -> {
        SourceRef source = unsupported.source();
        throw switch (unsupported.family()) {
          case CASE_ELSE -> CaseExpressionEvaluator.reject(source);
          case PATH -> PathExpressionEvaluator.reject(source);
          case NODE_REL -> PatternExpressionEvaluator.reject(source);
          case LAMBDA_PARAM -> LambdaParamEvaluator.reject(source);
          case LIST_LAMBDA -> ListLambdaEvaluator.reject(source);
          case LITERAL, REFERENCE, FUNCTION ->
              throw new AssertionError("implemented families are never placeholders");
        };
      }
      case ExpressionDescription.Function function -> {
        for (ExpressionDescription child : function.children()) {
          rejectPlaceholders(child);
        }
      }
      case ExpressionDescription.Literal ignored -> {}
      case ExpressionDescription.Reference ignored -> {}
    }
  }

  private static ExpressionEvaluator build(
      ExpressionDescription description,
      List<DataChunk> inputChunks,
      MemoryGovernor governor,
      MemoryScope scope) {
    return switch (description) {
      case ExpressionDescription.Literal literal ->
          LiteralExpressionEvaluator.create(literal, governor, scope);
      case ExpressionDescription.Reference reference ->
          ReferenceExpressionEvaluator.create(reference, inputChunks);
      case ExpressionDescription.Function function -> {
        List<ExpressionEvaluator> children = new ArrayList<>(function.children().size());
        try {
          for (ExpressionDescription child : function.children()) {
            children.add(build(child, inputChunks, governor, scope));
          }
          yield FunctionExpressionEvaluator.create(
              function, List.copyOf(children), governor, scope);
        } catch (RuntimeException | Error failure) {
          for (int i = children.size() - 1; i >= 0; i--) {
            children.get(i).close();
          }
          throw failure;
        }
      }
      case ExpressionDescription.Unsupported unsupported ->
          throw new AssertionError("placeholders are rejected before building");
    };
  }
}
