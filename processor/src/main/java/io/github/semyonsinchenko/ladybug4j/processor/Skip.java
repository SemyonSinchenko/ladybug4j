package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The skip: native {@code Skip} ({@code src/processor/operator/skip.cpp}). Workers share one
 * counter with one {@code getAndAdd} of the batch's tuple count per batch; batches entirely inside
 * the skipped prefix are dropped and the boundary batch loses its first positions in place. The
 * selection is restored before the child is pulled again, as native {@code restoreSelVector} does.
 * The total skipped across workers is exact.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the counter is per execution.
 */
public final class Skip implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final long skip;
  private final int[] scope;
  private final int selectChunk;
  private final int hash;

  Skip(int id, PhysicalOperator child, long skip, int[] scope, int selectChunk) {
    this.id = id;
    this.child = child;
    this.skip = skip;
    this.scope = scope.clone();
    this.selectChunk = selectChunk;
    this.hash = 31 * id + PhysicalOperatorType.SKIP.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.SKIP;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new Counter();
  }

  /** The shared row counter of a skip or limit. */
  static final class Counter implements OperatorSharedState {
    final AtomicLong rows = new AtomicLong();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    AtomicLong counter = ((Counter) worker.execution().sharedState(id)).rows;
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    DataChunk chunk = selectChunk < 0 ? null : chunks[selectChunk];
    SelectionEdits.Saved saved = chunk == null ? null : new SelectionEdits.Saved(chunk.capacity());
    ResultSet resultSet = worker.resultSet();
    return new StreamingState(id, worker) {
      private boolean edited;

      @Override
      boolean next() {
        long before;
        long available;
        do {
          if (edited) {
            saved.restore(chunk);
            edited = false;
          }
          if (!input.getNextTuple()) {
            return false;
          }
          available = SelectionEdits.tupleCount(chunks, scope, resultSet.multiplicity());
          before = counter.getAndAdd(available);
        } while (before + available <= skip);
        long toSkip = skip - before;
        if (toSkip > 0) {
          if (chunk == null) {
            throw new IllegalStateException("skip boundary inside an all-flat batch");
          }
          // Positions equal tuples only at multiplicity 1; the planner puts a multiplicity
          // reducer below every skip.
          if (resultSet.multiplicity() != 1) {
            throw new IllegalStateException(
                "skip boundary inside a batch with multiplicity " + resultSet.multiplicity());
          }
          saved.save(chunk);
          SelectionEdits.dropPrefix(chunk, (int) toSkip);
          edited = true;
        }
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, scope, resultSet.multiplicity()));
        return true;
      }
    };
  }

  @Override
  public String describe() {
    return "skip=" + skip + " selectChunk=" + selectChunk;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }
}
