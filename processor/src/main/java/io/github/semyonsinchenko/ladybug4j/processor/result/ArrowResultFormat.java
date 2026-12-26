package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultContext;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultWriter;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * The built-in result format: Arrow-layout {@link ResultBatch}es reserved by the execution's {@link
 * ResultHolder}. A batch is full at {@link ResultCollector#RESULT_BATCH_ROWS} rows or when a string
 * column reaches {@link ResultCollector#RESULT_BATCH_STRING_BYTES} bytes; the check runs after each
 * block, so a string column can pass the byte bound by at most one block. A new batch starts at the
 * previous batch's capacity, so only a worker's first batch grows its fixed-width columns.
 *
 * <p>It reads the layouts and the holder from the engine's own context, so it opens only on a
 * {@link RootResultContext}. Its batches hold every type the engine executes; what the client
 * boundary can export is the column check of the instance the database registers ({@link
 * #checkedBy}), which {@code main} supplies because the export mapping lives there.
 */
public final class ArrowResultFormat implements ResultFormat {

  /** The format's name: the default of every connection. */
  public static final String NAME = "arrow";

  /** The format that accepts every column: what executions without a prepared statement use. */
  public static final ArrowResultFormat INSTANCE = new ArrowResultFormat((names, types) -> {});

  private final BiConsumer<List<String>, List<LogicalType>> columnCheck;

  private ArrowResultFormat(BiConsumer<List<String>, List<LogicalType>> columnCheck) {
    this.columnCheck = columnCheck;
  }

  /**
   * The format whose {@link #check} is {@code columnCheck}; it writes exactly as {@link #INSTANCE}.
   */
  public static ArrowResultFormat checkedBy(
      BiConsumer<List<String>, List<LogicalType>> columnCheck) {
    return new ArrowResultFormat(columnCheck);
  }

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public void check(List<String> columnNames, List<LogicalType> columnTypes) {
    columnCheck.accept(columnNames, columnTypes);
  }

  /**
   * @throws IllegalArgumentException if {@code context} is not the engine's root-collector context
   */
  @Override
  public ResultWriter open(ResultContext context) {
    if (!(context instanceof RootResultContext root)) {
      throw new IllegalArgumentException(
          "the arrow result format opens only on the engine's result context");
    }
    return new Writer(root);
  }

  /** One worker's batches; its nested scratch is worker-local and lent to the open batch. */
  private static final class Writer implements ResultWriter {

    private final RootResultContext context;
    private final NestedValues[] nested;
    private ResultBatch batch;
    private long nextRows;
    private long nextStringBytes = RowBuffer.INITIAL_STRING_BYTES;
    private long copiedBefore;

    Writer(RootResultContext context) {
      this.context = context;
      this.nextRows = context.vectorCapacity();
      List<VectorLayout> layouts = context.layouts();
      this.nested = new NestedValues[layouts.size()];
      try {
        for (int c = 0; c < nested.length; c++) {
          if (layouts.get(c).isNested()) {
            nested[c] = new NestedValues(layouts.get(c), context.workerGovernor());
          }
        }
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = closeNested(null);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
    }

    @Override
    public void append(VectorView[] columns, int[] groupOf, int[][] positions, int rows) {
      if (batch == null) {
        batch =
            ResultBatch.start(
                context.columnNames(),
                context.columnTypes(),
                context.layouts(),
                context.results(),
                context.workerGovernor().metrics(),
                nextRows,
                nextStringBytes,
                nested);
      }
      batch.rows().append(columns, groupOf, positions, rows);
    }

    @Override
    public int room() {
      return batch == null
          ? ResultCollector.RESULT_BATCH_ROWS
          : ResultCollector.RESULT_BATCH_ROWS - (int) batch.rows().rows();
    }

    @Override
    public boolean full() {
      if (batch == null) {
        return false;
      }
      RowBuffer rows = batch.rows();
      return rows.rows() == ResultCollector.RESULT_BATCH_ROWS
          || rows.maxStringBytes() >= ResultCollector.RESULT_BATCH_STRING_BYTES;
    }

    @Override
    public int rowCount() {
      return batch == null ? 0 : batch.rowCount();
    }

    /** Returns the lent nested scratch and sizes the next batch at this one's capacity. */
    @Override
    public ResultUnit take() {
      if (batch == null) {
        throw new IllegalStateException("no result batch is open");
      }
      RowBuffer rows = batch.rows();
      nextRows = Math.max(context.vectorCapacity(), rows.capacity());
      nextStringBytes = Math.max(RowBuffer.INITIAL_STRING_BYTES, rows.stringCapacity());
      copiedBefore += rows.copiedBytes();
      rows.returnLentNested();
      ResultBatch taken = batch;
      batch = null;
      return taken;
    }

    @Override
    public long copiedBytes() {
      return copiedBefore + (batch == null ? 0 : batch.rows().copiedBytes());
    }

    @Override
    public void close() {
      RuntimeException failure = Cleanup.close(batch, null);
      batch = null;
      failure = closeNested(failure);
      if (failure != null) {
        throw failure;
      }
    }

    private RuntimeException closeNested(RuntimeException failure) {
      for (int c = 0; c < nested.length; c++) {
        failure = Cleanup.close(nested[c], failure);
        nested[c] = null;
      }
      return failure;
    }
  }
}
