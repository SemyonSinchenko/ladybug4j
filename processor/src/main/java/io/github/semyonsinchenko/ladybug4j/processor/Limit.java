package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The limit: native {@code Limit} ({@code src/processor/operator/limit.cpp}). Workers share one
 * counter with one {@code getAndAdd} of the batch's tuple count per batch; the overshooting batch
 * keeps only its first positions, and a worker whose batch starts at or past the limit stops. The
 * shared counter makes the total exactly the limit, or the input count if smaller.
 *
 * <p>The batch that reaches the limit, or starts past it, completes the pipeline early at this
 * operator's index ({@link WorkerContext#completeAt}): every worker stops pulling input at and
 * below the limit at its next batch or morsel, while operators above it drain the batch in
 * progress. Native stops only the worker that sees the limit; this execution-only divergence
 * changes which input is read, never the result count.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the counter is per execution.
 */
public final class Limit implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final long limit;
  private final int[] scope;
  private final int selectChunk;
  private final int hash;

  Limit(int id, PhysicalOperator child, long limit, int[] scope, int selectChunk) {
    this.id = id;
    this.child = child;
    this.limit = limit;
    this.scope = scope.clone();
    this.selectChunk = selectChunk;
    this.hash = 31 * id + PhysicalOperatorType.LIMIT.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.LIMIT;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new Skip.Counter();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    AtomicLong counter = ((Skip.Counter) worker.execution().sharedState(id)).rows;
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    DataChunk chunk = selectChunk < 0 ? null : chunks[selectChunk];
    ResultSet resultSet = worker.resultSet();
    return new StreamingState(id, worker) {
      @Override
      public boolean next() {
        if (!input.getNextTuple()) {
          return false;
        }
        long available = SelectionEdits.tupleCount(chunks, scope, resultSet.multiplicity());
        long before = counter.getAndAdd(available);
        if (before + available >= limit && worker.completeAt(pipelineIndex)) {
          profile.add(QueryProfile.Metric.EARLY_COMPLETIONS, operatorId, 1);
        }
        if (before + available > limit) {
          long keep = limit - before;
          if (keep <= 0) {
            return false;
          }
          if (chunk == null) {
            throw new IllegalStateException("limit boundary inside an all-flat batch");
          }
          // Positions equal tuples only at multiplicity 1; the planner puts a multiplicity
          // reducer below every limit.
          if (resultSet.multiplicity() != 1) {
            throw new IllegalStateException(
                "limit boundary inside a batch with multiplicity " + resultSet.multiplicity());
          }
          SelectionEdits.keepPrefix(chunk, (int) keep);
          profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, keep);
        } else {
          profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, available);
        }
        return true;
      }
    };
  }

  @Override
  public String describe() {
    return "limit=" + limit + " selectChunk=" + selectChunk;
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
