package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.util.List;

/**
 * The one-row source of a query without a pattern ({@code RETURN 1}): native {@code mapDummyScan}
 * maps it to an accumulated-table scan over one row ({@code src/processor/map/map_dummy_scan.cpp}).
 * It emits exactly one batch of one row and no vectors, once per execution.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}).
 */
public final class DummyScan implements PhysicalOperator {

  private final int id;
  private final int chunkPosition;
  private final boolean flat;
  private final int hash;

  public DummyScan(int id, int chunkPosition, boolean flat) {
    this.id = id;
    this.chunkPosition = chunkPosition;
    this.flat = flat;
    this.hash = 31 * id + PhysicalOperatorType.TABLE_FUNCTION_CALL.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.TABLE_FUNCTION_CALL;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of();
  }

  @Override
  public boolean isSource() {
    return true;
  }

  @Override
  public boolean repeatableSource() {
    return true;
  }

  @Override
  public int maxParallelism(ExecutionOptions options) {
    return 1;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new PrimaryKeyScanNodeTable.SingleMorsel();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
    PrimaryKeyScanNodeTable.SingleMorsel morsel =
        (PrimaryKeyScanNodeTable.SingleMorsel) worker.execution().sharedState(id);
    DataChunk chunk = worker.chunk(chunkPosition);
    return new StreamingState(id, worker) {
      @Override
      public boolean next() {
        if (!morsel.claim()) {
          worker.morsels().sourceExhausted();
          return false;
        }
        profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
        worker.morsels().morselClaimed(operatorId, 0, 1, null);
        chunk.reset(1);
        if (flat) {
          chunk.setFlatSingleValue(0);
          chunk.setCount(1);
        }
        profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, 1);
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
        return true;
      }
    };
  }

  @Override
  public String describe() {
    return "dummy one-row scan out=chunk " + chunkPosition;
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
