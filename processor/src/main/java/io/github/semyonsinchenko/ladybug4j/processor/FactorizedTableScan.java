package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The accumulated-table scan source: native {@code FTableScan} ({@code
 * src/processor/operator/table_scan/ftable_scan_function.cpp}) over the finalized table of a
 * flat-column accumulate. Workers draw row ranges of up to {@value #MORSEL_ROWS} rows (native
 * {@code DEFAULT_VECTOR_CAPACITY} for a table without unflat columns) and write each range densely
 * into the output chunk. Its child is the accumulate's collector or the recursive extend, the sink
 * of the dependency pipeline, which is finalized before this scan's pipeline starts.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the range dispenser is per execution.
 */
public final class FactorizedTableScan implements PhysicalOperator {

  static final int MORSEL_ROWS = Limits.DEFAULT_VECTOR_CAPACITY;

  private final int id;
  private final RowBufferSource child;
  private final int chunkPosition;
  private final int[] outputScope;
  private final int hash;

  FactorizedTableScan(int id, RowBufferSource child, int chunkPosition, int[] outputScope) {
    this.id = id;
    this.child = child;
    this.chunkPosition = chunkPosition;
    this.outputScope = outputScope.clone();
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
    return List.of(child.producer());
  }

  @Override
  public boolean isSource() {
    return true;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    RowBufferSource collected = (RowBufferSource) context.sharedState(child.producer().id());
    return new RowRanges(collected.finalized());
  }

  /**
   * Native {@code FTableScanSharedState}: row ranges of the accumulated tables, handed out once.
   */
  static final class RowRanges implements OperatorSharedState {

    private final List<RowBuffer> tables;
    private final int[] tableIndexes;
    private final long[] starts;
    private final int[] counts;
    private final AtomicInteger cursor = new AtomicInteger();

    RowRanges(List<RowBuffer> tables) {
      this.tables = tables;
      long rangeCount = 0;
      for (RowBuffer table : tables) {
        rangeCount = Math.addExact(rangeCount, (table.rows() + MORSEL_ROWS - 1) / MORSEL_ROWS);
      }
      int count = Math.toIntExact(rangeCount);
      this.tableIndexes = new int[count];
      this.starts = new long[count];
      this.counts = new int[count];
      int range = 0;
      for (int t = 0; t < tables.size(); t++) {
        long rows = tables.get(t).rows();
        for (long start = 0; start < rows; start += MORSEL_ROWS) {
          tableIndexes[range] = t;
          starts[range] = start;
          counts[range] = (int) Math.min(MORSEL_ROWS, rows - start);
          range++;
        }
      }
    }

    int next() {
      int index = cursor.getAndIncrement();
      return index < starts.length ? index : -1;
    }
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    RowRanges ranges = (RowRanges) worker.execution().sharedState(id);
    DataChunk chunk = worker.chunk(chunkPosition);
    List<VectorLayout> layouts = child.layouts();
    ValueVector[] vectors =
        VectorLayouts.install(chunk, layouts, worker.governor(), worker.scope());
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    NestedValues[] readers = RowBuffer.readers(layouts, worker.governor());
    return new StreamingState(id, worker) {
      @Override
      boolean next() {
        worker.checkCancelled(operatorId);
        if (completedEarly()) {
          return false;
        }
        int range = ranges.next();
        if (range < 0) {
          worker.morsels().sourceExhausted();
          return false;
        }
        int rows = ranges.counts[range];
        worker
            .morsels()
            .morselClaimed(operatorId, ranges.starts[range], ranges.starts[range] + rows, null);
        chunk.reset(rows);
        long copied =
            ranges
                .tables
                .get(ranges.tableIndexes[range])
                .copyRows(ranges.starts[range], rows, vectors, readers);
        profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
        profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, rows);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }

      @Override
      public void close() {
        RuntimeException failure = RowBuffer.closeReaders(readers, null);
        if (failure != null) {
          throw failure;
        }
      }
    };
  }

  @Override
  public String describe() {
    return "accumulated table of #"
        + child.producer().id()
        + " columns="
        + child.names()
        + " out=chunk "
        + chunkPosition;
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
