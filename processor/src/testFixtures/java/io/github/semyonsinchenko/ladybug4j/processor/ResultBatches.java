package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ResultStreamRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultStream;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Test fixtures for streamed results: result batches built from Java values through the same row
 * buffers and appends as the result collector, and a drained stream read row by row across its
 * batches. The drained form copies nothing; it keeps the batches open until it is closed.
 */
public final class ResultBatches {

  private ResultBatches() {}

  /**
   * A result holder over a fresh standalone governor of {@code limitBytes} in the result-stream
   * region mode with the default settings for that limit, as production's result holders are.
   */
  public static ResultHolder holder(long limitBytes) {
    return streamHolder(limitBytes, ResultStreamRegion.Settings.defaults(limitBytes));
  }

  /**
   * A result holder over a fresh standalone governor of {@code limitBytes} in the result-stream
   * region mode with {@code settings}, as production's result holders are.
   */
  public static ResultHolder streamHolder(long limitBytes, ResultStreamRegion.Settings settings) {
    return ResultHolder.create(
        new MemoryGovernor(limitBytes, new MemoryMetrics(), settings), "test result");
  }

  /**
   * One result batch per element of {@code batches}, reserved by {@code holder}. A batch is one
   * array per column, all of the same length, whose element type follows the column's logical type:
   * {@code Long[]} for {@code INT64} and {@code UINT64}, {@code Integer[]} for {@code INT32},
   * {@code UINT32}, and {@code DATE} (days), {@code Short[]} for {@code INT16} and {@code UINT16},
   * {@code Byte[]} for {@code INT8} and {@code UINT8}, {@code Double[]} for {@code DOUBLE}, {@code
   * Float[]} for {@code FLOAT}, {@code Boolean[]} for {@code BOOL}, {@code String[]} for {@code
   * STRING}, {@code InternalId[]} for {@code INTERNAL_ID}, and {@code BigInteger[]} for {@code
   * INT128}; a {@code null} element is a null cell. Through {@link #ofTypes}, a decimal holds its
   * scaled integers in the array of its physical width: {@code Short[]}, {@code Integer[]}, {@code
   * Long[]} or {@code BigInteger[]}.
   */
  public static List<ResultBatch> of(
      List<String> names,
      List<LogicalTypeId> types,
      List<List<Object[]>> batches,
      ResultHolder holder) {
    List<LogicalType> complete = new ArrayList<>(types.size());
    for (LogicalTypeId type : types) {
      complete.add(LogicalType.of(type));
    }
    return ofTypes(names, complete, batches, holder);
  }

  /**
   * {@link #of} over complete logical types: a nested column's array holds {@link NestedTestValues}
   * values (lists, structs, unions) and is appended through the same nested result collection as
   * the collector, so its batch holds canonical base-zero result storage.
   */
  public static List<ResultBatch> ofTypes(
      List<String> names,
      List<LogicalType> types,
      List<List<Object[]>> batches,
      ResultHolder holder) {
    List<VectorLayout> layouts = new ArrayList<>(types.size());
    for (LogicalType type : types) {
      layouts.add(layoutOf(type));
    }
    List<String> sharedNames = List.copyOf(names);
    List<LogicalType> sharedTypes = List.copyOf(types);
    List<ResultBatch> result = new ArrayList<>();
    for (List<Object[]> columns : batches) {
      ResultBatch batch =
          ResultBatch.start(
              sharedNames,
              sharedTypes,
              layouts,
              holder,
              holder.governor().metrics(),
              Limits.DEFAULT_VECTOR_CAPACITY,
              RowBuffer.INITIAL_STRING_BYTES,
              null);
      result.add(batch);
      append(batch.rows(), layouts, columns, holder.governor());
    }
    return result;
  }

  private static VectorLayout layoutOf(LogicalType type) {
    VectorLayout layout = NestedVectors.layoutOf(type);
    if (layout.isNested()) {
      return layout;
    }
    // A decimal's layout is its physical width's, which only the complete type knows.
    return nullable(
        type.id() == LogicalTypeId.DECIMAL
            ? VectorLayout.forPhysicalType(type.physicalType())
            : VectorLayouts.of(type.id()));
  }

  /**
   * Starts {@code plan} in {@code context} on {@code scheduler} with a test result holder and
   * drains its stream; the caller closes the drained result.
   *
   * @throws RuntimeException the stream's failure, after production ended
   */
  public static Drained execute(
      TaskScheduler scheduler, PhysicalPlan plan, ExecutionContext context) {
    return drain(start(scheduler, plan, context));
  }

  /** Starts {@code plan} with a test result holder; the stream's caller drains and closes it. */
  public static Stream start(TaskScheduler scheduler, PhysicalPlan plan, ExecutionContext context) {
    return start(scheduler, plan, context, 1L << 40);
  }

  /** {@link #execute} with result batches limited to {@code resultLimitBytes} in total. */
  public static Drained execute(
      TaskScheduler scheduler, PhysicalPlan plan, ExecutionContext context, long resultLimitBytes) {
    return drain(start(scheduler, plan, context, resultLimitBytes));
  }

  /** {@link #start} with result batches limited to {@code resultLimitBytes} in total. */
  public static Stream start(
      TaskScheduler scheduler, PhysicalPlan plan, ExecutionContext context, long resultLimitBytes) {
    return start(
        scheduler,
        plan,
        context,
        resultLimitBytes,
        ResultStreamRegion.Settings.defaults(resultLimitBytes));
  }

  /**
   * {@link #start} with result batches limited to {@code resultLimitBytes} in a result-stream
   * region of {@code settings}, such as a small retention cap that makes a memory bound tight.
   */
  public static Stream start(
      TaskScheduler scheduler,
      PhysicalPlan plan,
      ExecutionContext context,
      long resultLimitBytes,
      ResultStreamRegion.Settings settings) {
    ResultHolder holder = streamHolder(resultLimitBytes, settings);
    ResultStream stream =
        new QueryProcessor(scheduler).start(plan, context, holder, failure -> failure);
    return new Stream(stream, holder);
  }

  /**
   * {@link #start} with the root collector writing {@code format}'s units in a default
   * result-stream region of {@code resultLimitBytes}.
   */
  public static Stream start(
      TaskScheduler scheduler,
      PhysicalPlan plan,
      ExecutionContext context,
      long resultLimitBytes,
      ResultFormat format) {
    ResultHolder holder =
        streamHolder(resultLimitBytes, ResultStreamRegion.Settings.defaults(resultLimitBytes));
    ResultStream stream =
        new QueryProcessor(scheduler).start(plan, context, holder, format, failure -> failure);
    return new Stream(stream, holder);
  }

  /** Drains {@code stream} to its end; on failure closes it and its batches and rethrows. */
  public static Drained drain(Stream stream) {
    List<ResultBatch> batches = new ArrayList<>();
    try {
      for (ResultBatch batch = stream.stream().next();
          batch != null;
          batch = stream.stream().next()) {
        batches.add(batch);
      }
    } catch (RuntimeException failure) {
      for (ResultBatch batch : batches) {
        batch.close();
      }
      try {
        stream.close();
      } catch (RuntimeException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
    return new Drained(stream, batches);
  }

  /** A started stream and its test holder; closing it releases the consumer's holder token. */
  public record Stream(ResultStream stream, ResultHolder holder) implements AutoCloseable {

    @Override
    public void close() {
      try {
        stream.close();
      } finally {
        holder.release();
      }
    }
  }

  /** Every batch of a drained stream, read by row across the batches in hand-off order. */
  public static final class Drained implements AutoCloseable {

    private final Stream stream;
    private final List<ResultBatch> batches;
    private final long[] starts;

    Drained(Stream stream, List<ResultBatch> batches) {
      this.stream = stream;
      this.batches = List.copyOf(batches);
      this.starts = new long[batches.size() + 1];
      for (int i = 0; i < batches.size(); i++) {
        starts[i + 1] = starts[i] + batches.get(i).rowCount();
      }
    }

    /** The batches in hand-off order. */
    public List<ResultBatch> batches() {
      return batches;
    }

    /** The stream, whose profile is complete. */
    public ResultStream stream() {
      return stream.stream();
    }

    public long rowCount() {
      return starts[starts.length - 1];
    }

    public int columnCount() {
      return stream.stream().columnCount();
    }

    public LogicalTypeId columnType(int column) {
      return stream.stream().columnType(column);
    }

    public boolean isNull(long row, int column) {
      int batch = batch(row);
      return batches.get(batch).isNull((int) (row - starts[batch]), column);
    }

    public long getLong(long row, int column) {
      int batch = batch(row);
      return batches.get(batch).getLong((int) (row - starts[batch]), column);
    }

    public double getDouble(long row, int column) {
      int batch = batch(row);
      return batches.get(batch).getDouble((int) (row - starts[batch]), column);
    }

    public BigInteger getBigInteger(long row, int column) {
      int batch = batch(row);
      return batches.get(batch).getBigInteger((int) (row - starts[batch]), column);
    }

    public boolean getBoolean(long row, int column) {
      int batch = batch(row);
      return batches.get(batch).getBoolean((int) (row - starts[batch]), column);
    }

    public String getString(long row, int column) {
      int batch = batch(row);
      return batches.get(batch).getString((int) (row - starts[batch]), column);
    }

    public InternalId getInternalId(long row, int column) {
      int batch = batch(row);
      return batches.get(batch).getInternalId((int) (row - starts[batch]), column);
    }

    private int batch(long row) {
      if (row < 0 || row >= rowCount()) {
        throw new IndexOutOfBoundsException("row " + row + " outside [0, " + rowCount() + ")");
      }
      int low = 0;
      int high = batches.size() - 1;
      while (low < high) {
        int middle = (low + high + 1) >>> 1;
        if (starts[middle] <= row) {
          low = middle;
        } else {
          high = middle - 1;
        }
      }
      return low;
    }

    /**
     * Closes every batch and the stream, then checks that the result's holder closed with every
     * byte it reserved returned.
     */
    @Override
    public void close() {
      for (ResultBatch batch : batches) {
        batch.close();
      }
      MemoryGovernor governor = stream.holder().governor();
      stream.close();
      if (!stream.holder().isClosed() || governor.outstandingBytes() != 0) {
        throw new AssertionError(
            "the result holder kept " + governor.outstandingBytes() + " bytes after close");
      }
    }
  }

  private static VectorLayout nullable(VectorLayout layout) {
    return switch (layout.form()) {
      case FIXED_WIDTH -> VectorLayout.fixedWidth(layout.byteWidth(), true);
      case BOOLEAN -> VectorLayout.booleanLayout(true);
      case UTF8 -> VectorLayout.utf8(true);
      case INTERNAL_ID -> VectorLayout.internalId(true);
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> layout;
      case UNSUPPORTED -> throw new IllegalArgumentException(layout.unsupportedKind());
    };
  }

  private static void append(
      RowBuffer table,
      List<VectorLayout> layouts,
      List<Object[]> columns,
      MemoryGovernor governor) {
    int rows = columns.isEmpty() ? 0 : columns.getFirst().length;
    int chunk = Limits.DEFAULT_VECTOR_CAPACITY;
    int[] positions = new int[chunk];
    for (int i = 0; i < chunk; i++) {
      positions[i] = i;
    }
    for (int start = 0; start < rows; start += chunk) {
      int count = Math.min(chunk, rows - start);
      try (MemoryScope vectors = MemoryScope.create("test vectors", ScopeRole.QUERY)) {
        DataChunkState state = DataChunkState.create(chunk, governor, vectors);
        List<ValueVector> vectorList = new ArrayList<>();
        try {
          VectorView[] views = new VectorView[columns.size()];
          for (int c = 0; c < columns.size(); c++) {
            VectorLayout layout = layouts.get(c);
            if (layout.isNested()) {
              ValueVector vector = ValueVector.allocate(layout, chunk, state, governor, vectors, 0);
              vectorList.add(vector);
              NestedTestValues.write(
                  vector, java.util.Arrays.asList(columns.get(c)).subList(start, start + count));
              views[c] = vector.view();
              continue;
            }
            ValueVector vector = ValueVector.allocate(layout, chunk, state, governor, vectors);
            vectorList.add(vector);
            vector.setBaseAndCount(0, count);
            for (int i = 0; i < count; i++) {
              set(vector, layout, columns.get(c)[start + i], i);
            }
            views[c] = vector.view();
          }
          table.append(views, new int[columns.size()], new int[][] {positions}, count);
        } finally {
          for (ValueVector vector : vectorList) {
            vector.close();
          }
          state.close();
        }
      }
    }
  }

  private static void set(ValueVector vector, VectorLayout layout, Object value, int index) {
    if (value == null) {
      if (layout.form() == VectorLayout.Form.UTF8) {
        vector.appendUtf8(index, new byte[0]);
      }
      vector.setNull(index);
      return;
    }
    switch (value) {
      case Long longValue -> vector.setLong(index, longValue);
      case Integer intValue -> vector.setInt(index, intValue);
      case Short shortValue -> vector.setShort(index, shortValue);
      case Byte byteValue -> vector.setByte(index, byteValue);
      case Double doubleValue -> vector.setDouble(index, doubleValue);
      case Float floatValue -> vector.setFloat(index, floatValue);
      case Boolean booleanValue -> vector.setBoolean(index, booleanValue);
      case String text -> vector.appendUtf8(index, text.getBytes(StandardCharsets.UTF_8));
      case InternalId id -> vector.setId(index, id);
      case BigInteger big ->
          vector.setInt128(index, big.longValue(), big.shiftRight(64).longValue());
      default -> throw new IllegalArgumentException("no test value of " + value.getClass());
    }
  }
}
