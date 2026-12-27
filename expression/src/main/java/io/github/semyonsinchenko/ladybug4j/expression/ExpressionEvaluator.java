package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;

/**
 * A worker-local evaluator of one expression tree node over selected batches. Native counterpart:
 * {@code evaluator::ExpressionEvaluator} of {@code src/include/expression_evaluator}.
 *
 * <p>An evaluator is created from a shared {@link ExpressionDescription} by {@link
 * ExpressionEvaluators#create} and belongs to one worker. Its result vector either is an input
 * vector (a reference), a one-row flat vector it owns (a literal, or a function over only flat
 * inputs), or a vector it owns that shares the row domain of its first unflat input. Owned result
 * buffers are allocated once, reused for every batch, and released by {@link #close()}.
 *
 * <p>Evaluation evaluates children left to right, each over the rows where it is needed: a {@code
 * CASE} branch over its own rows, the right operand of {@code AND} and {@code OR} that may raise
 * over the rows the left leaves undecided, every other child over the parent's whole selection. The
 * first error is a pure function of the tree and the selection and equals the row reference
 * evaluator's.
 */
public sealed interface ExpressionEvaluator extends AutoCloseable
    permits LiteralExpressionEvaluator,
        ReferenceExpressionEvaluator,
        FunctionExpressionEvaluator,
        LambdaParamEvaluator,
        ListLambdaEvaluator,
        ListReduceEvaluator,
        CaseExpressionEvaluator,
        ShortCircuitEvaluator {

  /**
   * The result vector of the latest evaluation. Valid at the selected positions of the result row
   * domain until the next evaluation; borrowed, never closed by the caller.
   */
  ValueVector resultVector();

  /** Whether the result is one flat value rather than a selected row domain. */
  boolean isResultFlat();

  /**
   * The one-row flat chunk whose only vector is {@link #resultVector()}, when the evaluator owns
   * one (a literal, or a function over only flat inputs), or {@code null} (a reference, or a
   * function sharing an unflat input's row domain). The chunk is borrowed: callers may read and
   * group it, never close it before the evaluator closes; closing it is idempotent.
   */
  DataChunk ownedResultChunk();

  /**
   * Evaluates the selected positions of the result row domain's current selection.
   *
   * @throws ExpressionEvaluationException for the first failing position; no result of the batch is
   *     published
   */
  void evaluate();

  /**
   * Evaluates this Boolean expression as a filter. For a flat result, returns whether the single
   * value is a valid {@code true} and leaves every selection unchanged. Otherwise refines {@code
   * chunk}'s selection in place to the positions whose result is a valid {@code true}, in ascending
   * order, as a bitmask over a bitmask selection and as indexed positions otherwise, and returns
   * whether any position passed. Vector data is never copied or compacted.
   *
   * @throws ExpressionEvaluationException for the first failing position; the selection is then
   *     unchanged
   * @throws IllegalStateException if {@code chunk} does not own the result's row domain, a planner
   *     invariant violation
   */
  boolean select(DataChunk chunk);

  /** Releases every buffer the evaluator and its children own, exactly once; idempotent. */
  @Override
  void close();
}
