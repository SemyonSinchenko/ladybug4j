package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.storage.ScanRowFilter;
import java.util.List;

/**
 * A node or relationship scan's scan predicates for one worker (change 126 design D2): one stage
 * and one evaluator per predicate over the worker's scan chunk, in the scan's cost order; the scan
 * decodes a stage's slots only at the rows the earlier stages kept. The predicates never raise, so
 * the order changes only the work.
 *
 * <p>Predicates that keep most rows save no decoding while the scan decodes their slots twice and
 * the filters above evaluate them again, so the filter declines batches once its sampled rows kept
 * more than {@link #KEEP_LIMIT} of their input, and samples every {@link #SAMPLE_INTERVAL}th
 * declined batch to follow a change of selectivity. The counts are worker-local primitives. An
 * extend owns its predicates (change 135.2): no filter above re-applies them, so an owned filter
 * never declines.
 *
 * <p>Lifetime: worker-local; {@link #open} creates the evaluators once the worker's scan chunk
 * carries its vectors, and {@link #close()} releases them.
 */
final class ScanPredicateFilter implements ScanRowFilter, AutoCloseable {

  private final boolean[] reads;
  private final boolean[][] stageReads;
  private final List<ExpressionDescription> expressions;
  private final ExpressionEvaluator[] evaluators;
  private final SelectionCursor cursor = new SelectionCursor();
  private final boolean owned;

  /** The kept share of sampled rows above which the scan stops applying the predicates. */
  static final double KEEP_LIMIT = 0.5;

  /** While declining, every this many batches is filtered again to refresh the counts. */
  static final int SAMPLE_INTERVAL = 16;

  /** Rows above which the counts halve, so older batches weigh less. */
  private static final long DECAY_ROWS = 1L << 20;

  private long rowsIn;
  private long rowsKept;
  private long batches;

  ScanPredicateFilter(
      boolean[] reads,
      boolean[][] stageReads,
      List<ExpressionDescription> expressions,
      boolean owned) {
    this.owned = owned;
    this.reads = reads;
    this.stageReads = stageReads;
    this.expressions = List.copyOf(expressions);
    this.evaluators = new ExpressionEvaluator[expressions.size()];
  }

  /** Creates the evaluators over the worker's chunks; on failure the created ones are closed. */
  void open(WorkerContext worker) {
    try {
      for (int i = 0; i < evaluators.length; i++) {
        evaluators[i] =
            ExpressionEvaluators.create(
                expressions.get(i),
                worker.chunks(),
                worker.parameters(),
                worker.governor(),
                worker.scope());
      }
    } catch (RuntimeException | Error failure) {
      close();
      throw failure;
    }
  }

  @Override
  public boolean active() {
    return owned || applies(rowsIn, rowsKept, ++batches);
  }

  /** Whether batch {@code batch} (counted from one) is filtered after these sampled counts. */
  static boolean applies(long rowsIn, long rowsKept, long batch) {
    return rowsKept <= KEEP_LIMIT * rowsIn || batch % SAMPLE_INTERVAL == 0;
  }

  @Override
  public int stages() {
    return evaluators.length;
  }

  @Override
  public boolean reads(int stage, int slot) {
    return slot < stageReads[stage].length && stageReads[stage][slot];
  }

  @Override
  public boolean reads(int slot) {
    return slot < reads.length && reads[slot];
  }

  @Override
  public int filter(int stage, DataChunk output, int count, int[] kept) {
    if (stage == 0) {
      if (rowsIn > DECAY_ROWS) {
        rowsIn >>= 1;
        rowsKept >>= 1;
      }
      rowsIn += count;
    }
    int passing = 0;
    if (evaluators[stage].select(output)) {
      cursor.reset(output.state().selection());
      for (int position = cursor.next(); position >= 0; position = cursor.next()) {
        kept[passing++] = position;
      }
    }
    if (passing == 0 || stage == evaluators.length - 1) {
      rowsKept += passing;
    }
    return passing;
  }

  @Override
  public void close() {
    RuntimeException failure = null;
    for (int i = 0; i < evaluators.length; i++) {
      ExpressionEvaluator evaluator = evaluators[i];
      evaluators[i] = null;
      if (evaluator == null) {
        continue;
      }
      try {
        evaluator.close();
      } catch (RuntimeException closeFailure) {
        failure = Cleanup.attach(failure, closeFailure);
      }
    }
    if (failure != null) {
      throw failure;
    }
  }
}
