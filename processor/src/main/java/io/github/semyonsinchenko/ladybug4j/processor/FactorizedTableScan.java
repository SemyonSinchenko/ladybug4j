package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The accumulated-table scan source: native {@code FTableScan} ({@code
 * src/processor/operator/table_scan/ftable_scan_function.cpp}) over the finalized table of an
 * accumulate. Workers draw row ranges of up to the execution's vector capacity in rows. When every
 * column goes to one output chunk, each range is written densely into it (native {@code
 * DEFAULT_VECTOR_CAPACITY} morsels). When the columns go to several chunks, as for an accumulate
 * whose payloads lay in several groups, each batch is one accumulated row written at row 0 of every
 * chunk, so the chunks' cross product is that row alone (native one-tuple morsels of a table with
 * unflat columns; the collector already expanded every tuple into rows). A single-state chunk keeps
 * the flat single value its task set up. Its child is the accumulate's collector or the recursive
 * extend, the sink of the dependency pipeline, which is finalized before this scan's pipeline
 * starts.
 *
 * <p>Two forms serve optional matches (change 116). An expressions scan reads only some columns of
 * a correlated leg's outer accumulate ({@code scanColumns}); several scans may read one finalized
 * table, which its collector's shared state owns until the execution closes. An optional
 * accumulate's scan yields one row of nulls when no worker accumulated a row, as native {@code
 * ResultCollector::finalizeInternal} appends one for {@code OPTIONAL_}; that is decided once, after
 * every worker finished, so the result does not depend on the worker count.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the range dispenser is per execution.
 */
public final class FactorizedTableScan implements PhysicalOperator {

  private final int id;
  private final RowBufferSource child;

  /** The output chunk of each column, in column order. */
  private final int[] columnChunks;

  /** The distinct output chunks in first-column order, and whether each is single-state. */
  private final int[] chunks;

  private final boolean[] singleState;
  private final int[] outputScope;

  /** The table column read into each output column, in output order. */
  private final int[] scanColumns;

  private final boolean nullRowWhenEmpty;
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
    this(
        id,
        child,
        columnChunks,
        singleStateChunks,
        outputScope,
        java.util.stream.IntStream.range(0, child.layouts().size()).toArray(),
        false);
  }

  /**
   * A scan of the table columns {@code scanColumns}, output column {@code c} written into chunk
   * {@code columnChunks[c]}; with {@code nullRowWhenEmpty}, one row of nulls when the table is
   * empty.
   */
  FactorizedTableScan(
      int id,
      RowBufferSource child,
      int[] columnChunks,
      int[] singleStateChunks,
      int[] outputScope,
      int[] scanColumns,
      boolean nullRowWhenEmpty) {
    if (scanColumns.length != columnChunks.length) {
      throw new IllegalArgumentException("one output chunk per scanned column");
    }
    this.scanColumns = scanColumns.clone();
    this.nullRowWhenEmpty = nullRowWhenEmpty;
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
  public int[] sharedStateReads() {
    return new int[] {child.producer().id()};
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

  /** The accumulated table is read, never consumed, until its last reading pipeline ends. */
  @Override
  public boolean repeatableSource() {
    return true;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    RowBufferSource collected = (RowBufferSource) context.sharedState(child.producer().id());
    return new RowRanges(collected.finalized(), nullRowWhenEmpty, context.vectorCapacity());
  }

  /**
   * The output layouts in output order: the scanned columns' layouts, internal IDs nullable when
   * the scan may yield its row of nulls.
   */
  private List<VectorLayout> outputLayouts() {
    List<VectorLayout> layouts = child.layouts();
    List<VectorLayout> result = new java.util.ArrayList<>(scanColumns.length);
    for (int column : scanColumns) {
      VectorLayout layout = layouts.get(column);
      result.add(
          nullRowWhenEmpty && layout.form() == VectorLayout.Form.INTERNAL_ID && !layout.nullable()
              ? VectorLayout.internalId(true)
              : layout);
    }
    return result;
  }

  /** The table-column vector array {@link RowBuffer#copyRows} reads: null for unscanned columns. */
  private ValueVector[] tableVectors(ValueVector[] outputs) {
    ValueVector[] result = new ValueVector[child.layouts().size()];
    for (int c = 0; c < scanColumns.length; c++) {
      result[scanColumns[c]] = outputs[c];
    }
    return result;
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

    /**
     * Set when the table is empty and the scan yields one row of nulls, until a worker takes it.
     */
    private final java.util.concurrent.atomic.AtomicBoolean nullRow;

    RowRanges(List<RowBuffer> tables, boolean nullRowWhenEmpty, int morselRows) {
      this.tables = tables;
      long rangeCount = 0;
      for (RowBuffer table : tables) {
        rangeCount = Math.addExact(rangeCount, (table.rows() + morselRows - 1) / morselRows);
      }
      int count = Math.toIntExact(rangeCount);
      this.tableIndexes = new int[count];
      this.starts = new long[count];
      this.counts = new int[count];
      int range = 0;
      for (int t = 0; t < tables.size(); t++) {
        long rows = tables.get(t).rows();
        for (long start = 0; start < rows; start += morselRows) {
          tableIndexes[range] = t;
          starts[range] = start;
          counts[range] = (int) Math.min(morselRows, rows - start);
          range++;
        }
      }
      this.nullRow = new java.util.concurrent.atomic.AtomicBoolean(nullRowWhenEmpty && count == 0);
    }

    /** Whether the calling worker takes the one row of nulls of an empty optional accumulate. */
    boolean takeNullRow() {
      return nullRow.compareAndSet(true, false);
    }

    int next() {
      int index = cursor.getAndIncrement();
      return index < starts.length ? index : -1;
    }

    /** The rows of every range, plus the row of nulls of an empty optional accumulate. */
    long rows() {
      long rows = nullRow.get() ? 1 : 0;
      for (int count : counts) {
        rows += count;
      }
      return rows;
    }
  }

  /** The rows of a one-chunk scan; a scan over several chunks hands out single rows. */
  @Override
  public long exactWork(ExecutionContext context) {
    return chunks.length > 1 ? -1 : ((RowRanges) context.sharedState(id)).rows();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    List<VectorLayout> layouts = outputLayouts();
    if (chunks.length > 1) {
      return perRow(worker, layouts);
    }
    RowRanges ranges = (RowRanges) worker.execution().sharedState(id);
    DataChunk chunk = worker.chunk(chunks[0]);
    ValueVector[] outputs =
        VectorLayouts.install(chunk, layouts, worker.governor(), worker.scope());
    ValueVector[] vectors = tableVectors(outputs);
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    NestedValues[] readers = RowBuffer.readers(child.layouts(), worker.governor());
    return new StreamingState(id, worker) {
      // A range longer than this pipeline's chunk (change 151.4: ranges follow the execution's
      // capacity, a pipeline's chunks may be smaller) is copied in several batches.
      private int pending = -1;
      private int pendingOffset;

      @Override
      boolean next() {
        worker.checkCancelled(operatorId);
        if (completedEarly()) {
          return false;
        }
        int range = pending >= 0 ? pending : ranges.next();
        if (range < 0) {
          if (ranges.takeNullRow()) {
            chunk.reset(1);
            for (ValueVector output : outputs) {
              output.setNull(0);
            }
            profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
            profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, 1);
            return true;
          }
          worker.morsels().sourceExhausted();
          return false;
        }
        int total = ranges.counts[range];
        int offset = pendingOffset;
        if (offset == 0) {
          worker
              .morsels()
              .morselClaimed(operatorId, ranges.starts[range], ranges.starts[range] + total, null);
          profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
        }
        int rows = Math.min(total - offset, chunk.capacity());
        if (offset + rows < total) {
          pending = range;
          pendingOffset = offset + rows;
        } else {
          pending = -1;
          pendingOffset = 0;
        }
        chunk.reset(rows);
        long copied =
            ranges
                .tables
                .get(ranges.tableIndexes[range])
                .copyRows(ranges.starts[range] + offset, rows, vectors, readers);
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

  private boolean isSingleState(int chunkPosition) {
    for (int i = 0; i < chunks.length; i++) {
      if (chunks[i] == chunkPosition) {
        return singleState[i];
      }
    }
    return false;
  }

  /** One accumulated row per batch, each column at row 0 of its own chunk. */
  private OperatorLocalState perRow(WorkerContext worker, List<VectorLayout> layouts) {
    RowRanges ranges = (RowRanges) worker.execution().sharedState(id);
    DataChunk[] outputs = new DataChunk[chunks.length];
    ValueVector[] columns = new ValueVector[layouts.size()];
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
          columns[c] = installed[slot++];
        }
      }
    }
    ValueVector[] vectors = tableVectors(columns);
    DataChunk[] all = worker.chunks().toArray(DataChunk[]::new);
    NestedValues[] readers = RowBuffer.readers(child.layouts(), worker.governor());
    // The columns of single-state chunks: their chunk keeps the task's flat single value, so the
    // scan declares their one-row window itself instead of resetting the chunk.
    int singleStateColumns = 0;
    for (int c = 0; c < columnChunks.length; c++) {
      singleStateColumns += isSingleState(columnChunks[c]) ? 1 : 0;
    }
    ValueVector[] singleStateVectors = new ValueVector[singleStateColumns];
    for (int c = 0, next = 0; c < columnChunks.length; c++) {
      if (isSingleState(columnChunks[c])) {
        singleStateVectors[next++] = columns[c];
      }
    }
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
            if (ranges.takeNullRow()) {
              for (int i = 0; i < outputs.length; i++) {
                if (!singleState[i]) {
                  outputs[i].reset(1);
                }
              }
              for (ValueVector column : singleStateVectors) {
                column.resetForReuse();
                column.setBaseAndCount(0, 1);
              }
              for (ValueVector column : columns) {
                column.setNull(0);
              }
              profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
              profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, 1);
              return true;
            }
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
        for (ValueVector column : singleStateVectors) {
          column.resetForReuse();
          column.setBaseAndCount(0, 1);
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
        + scannedNames()
        + (nullRowWhenEmpty ? " null row when empty" : "")
        + (chunks.length == 1
            ? " out=chunk " + chunks[0]
            : " out=chunks " + java.util.Arrays.toString(columnChunks) + " one row per batch");
  }

  private List<String> scannedNames() {
    List<String> result = new java.util.ArrayList<>(scanColumns.length);
    for (int column : scanColumns) {
      result.add(child.names().get(column));
    }
    return result;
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
