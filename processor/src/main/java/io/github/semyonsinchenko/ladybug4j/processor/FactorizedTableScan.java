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
 * src/processor/operator/table_scan/ftable_scan_function.cpp}) over the finalized table of an
 * accumulate. Workers draw row ranges of up to {@value #MORSEL_ROWS} rows. When every column goes
 * to one output chunk, each range is written densely into it (native {@code
 * DEFAULT_VECTOR_CAPACITY} morsels). When the columns go to several chunks, as for an accumulate
 * whose payloads lay in several groups, each batch is one accumulated row written at row 0 of every
 * chunk, so the chunks' cross product is that row alone (native one-tuple morsels of a table with
 * unflat columns; the collector already expanded every tuple into rows). A single-state chunk keeps
 * the flat single value its task set up. Its child is the accumulate's collector or the recursive
 * extend, the sink of the dependency pipeline, which is finalized before this scan's pipeline
 * starts.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the range dispenser is per execution.
 */
public final class FactorizedTableScan implements PhysicalOperator {

  static final int MORSEL_ROWS = Limits.DEFAULT_VECTOR_CAPACITY;

  private final int id;
  private final RowBufferSource child;

  /** The output chunk of each column, in column order. */
  private final int[] columnChunks;

  /** The distinct output chunks in first-column order, and whether each is single-state. */
  private final int[] chunks;

  private final boolean[] singleState;
  private final int[] outputScope;
  private final int hash;

  /** A scan writing every column densely into {@code chunkPosition}. */
  FactorizedTableScan(int id, RowBufferSource child, int chunkPosition, int[] outputScope) {
    this(id, child, filled(child.layouts().size(), chunkPosition), new int[0], outputScope);
  }

  /**
   * A scan writing column {@code c} into chunk {@code columnChunks[c]}; the columns of one chunk
   * are its slots {@code [0, m)} in column order. {@code singleStateChunks} lists the chunks whose
   * groups are single-state.
   */
  FactorizedTableScan(
      int id,
      RowBufferSource child,
      int[] columnChunks,
      int[] singleStateChunks,
      int[] outputScope) {
    this.id = id;
    this.child = child;
    this.columnChunks = columnChunks.clone();
    this.chunks = java.util.Arrays.stream(columnChunks).distinct().toArray();
    this.singleState = new boolean[chunks.length];
    for (int i = 0; i < chunks.length; i++) {
      for (int single : singleStateChunks) {
        singleState[i] |= chunks[i] == single;
      }
    }
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.TABLE_FUNCTION_CALL.stableCode();
  }

  private static int[] filled(int length, int value) {
    int[] result = new int[length];
    java.util.Arrays.fill(result, value);
    return result;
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
    List<VectorLayout> layouts = child.layouts();
    if (chunks.length > 1) {
      return perRow(worker, layouts);
    }
    RowRanges ranges = (RowRanges) worker.execution().sharedState(id);
    DataChunk chunk = worker.chunk(chunks[0]);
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

  /** One accumulated row per batch, each column at row 0 of its own chunk. */
  private OperatorLocalState perRow(WorkerContext worker, List<VectorLayout> layouts) {
    RowRanges ranges = (RowRanges) worker.execution().sharedState(id);
    DataChunk[] outputs = new DataChunk[chunks.length];
    ValueVector[] vectors = new ValueVector[layouts.size()];
    for (int i = 0; i < chunks.length; i++) {
      outputs[i] = worker.chunk(chunks[i]);
      List<VectorLayout> chunkLayouts = new java.util.ArrayList<>();
      for (int c = 0; c < columnChunks.length; c++) {
        if (columnChunks[c] == chunks[i]) {
          chunkLayouts.add(layouts.get(c));
        }
      }
      ValueVector[] installed =
          VectorLayouts.install(outputs[i], chunkLayouts, worker.governor(), worker.scope());
      int slot = 0;
      for (int c = 0; c < columnChunks.length; c++) {
        if (columnChunks[c] == chunks[i]) {
          vectors[c] = installed[slot++];
        }
      }
    }
    DataChunk[] all = worker.chunks().toArray(DataChunk[]::new);
    NestedValues[] readers = RowBuffer.readers(layouts, worker.governor());
    return new StreamingState(id, worker) {
      private RowBuffer table;
      private long row;
      private int remaining;

      @Override
      boolean next() {
        worker.checkCancelled(operatorId);
        if (completedEarly()) {
          return false;
        }
        if (remaining == 0) {
          int range = ranges.next();
          if (range < 0) {
            worker.morsels().sourceExhausted();
            return false;
          }
          table = ranges.tables.get(ranges.tableIndexes[range]);
          row = ranges.starts[range];
          remaining = ranges.counts[range];
          worker.morsels().morselClaimed(operatorId, row, row + remaining, null);
          profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
        }
        for (int i = 0; i < outputs.length; i++) {
          if (!singleState[i]) {
            outputs[i].reset(1);
          }
        }
        long copied = table.copyRows(row, 1, vectors, readers);
        row++;
        remaining--;
        profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(all, outputScope, worker.resultSet().multiplicity()));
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
        + (chunks.length == 1
            ? " out=chunk " + chunks[0]
            : " out=chunks " + java.util.Arrays.toString(columnChunks) + " one row per batch");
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
