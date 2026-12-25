package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;

/**
 * A generated kernel for one predicate stage of a scan ({@link PredicateScan}): it evaluates the
 * stage's conjunct over a range of rows of the scan's chunk, whose read slots hold the rows' values
 * (base 0), and writes the ascending indices of the rows whose predicate is a valid {@code true}
 * into {@code kept}. It agrees with the stage's interpreted evaluator on every row, including the
 * error: a conjunct that may raise fails with the {@code ExpressionEvaluationException} the
 * interpreted evaluator throws for the same rows (node, row in the scan chunk, message), and then
 * reports no kept row.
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

  /**
   * Evaluates the stage over rows {@code [start, start + count)} and writes the ascending indices
   * of the kept rows into {@code kept} from {@code keptOffset} on; returns how many it wrote. A
   * stage over the extend's bound side runs once per served parent's rows with that parent as its
   * flat inputs' selected position; any other stage runs once over the window.
   */
  int filter(DataChunk chunk, int start, int count, int[] kept, int keptOffset);

  @Override
  void close();
}
