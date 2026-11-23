package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;

/**
 * A generated kernel for one stage of an extend's owned predicates (change 135.16, re-implementing
 * change 135.2's step 3): it evaluates the stage's conjunct over rows {@code [0, count)} of the
 * extend's scan chunk, whose read slots hold the rows' values (base 0) under an {@code ALL}
 * selection, and writes the ascending indices of the rows whose predicate is a valid {@code true}
 * into {@code kept[0, result)}. It agrees with the stage's interpreted evaluator on every row,
 * including the error: a conjunct that may raise fails with the {@code
 * ExpressionEvaluationException} the interpreted evaluator throws for the same rows (node, row in
 * the scan chunk, message), and then reports no kept row.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); it borrows the chunk for one call only and
 * releases its scratch exactly once when closed. A {@link Factory} is immutable plan state shared
 * by every worker of an execution ({@code IMMUTABLE_PLAN}).
 */
public interface ScanPredicateStage extends AutoCloseable {

  /** Creates one worker's kernel of a compiled predicate stage. */
  interface Factory {

    /** The worker's kernel; on failure nothing it created stays allocated. */
    ScanPredicateStage create(WorkerContext worker);
  }

  /** Evaluates the stage; see the interface description. */
  int filter(DataChunk chunk, int count, int[] kept);

  @Override
  void close();
}
