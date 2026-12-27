package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.testing.RetainedBytes;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedPublication;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import java.lang.foreign.MemorySegment;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Result collection of nested columns: selected rows of a nonzero-base nested input are gathered
 * once, through the shared nested operations, into canonical base-zero result storage with the
 * copied bytes reported; publication then retains that storage recursively without a copy and rolls
 * back every retain when a later column fails.
 */
class ResultCollectorNestedTest {

  static final List<LogicalType> TYPES =
      List.of(
          LogicalType.list(LogicalType.INT64),
          LogicalType.struct(
              List.of(
                  new StructField("a", LogicalType.BOOL),
                  new StructField("b", LogicalType.list(LogicalType.STRING)))),
          LogicalType.union(
              List.of(
                  new StructField("i", LogicalType.INT64),
                  new StructField("s", LogicalType.STRING))),
          LogicalType.array(LogicalType.STRING, 2),
          LogicalType.map(LogicalType.STRING, LogicalType.INT64));

  static final List<String> NAMES = List.of("ints", "pair", "choice", "words", "entries");

  /** The value written at physical row {@code p} of column {@code column}. */
  static Object written(int column, long p) {
    return switch (column) {
      case 0 -> {
        if (p % 5 == 4) {
          yield null;
        }
        List<Object> values = new ArrayList<>();
        for (int k = 0; k < p % 4; k++) {
          values.add(k == 1 && p % 3 == 0 ? null : p * 10 + k);
        }
        yield values;
      }
      case 1 -> {
        if (p % 7 == 6) {
          yield null;
        }
        List<Object> texts = new ArrayList<>();
        for (int k = 0; k < p % 3; k++) {
          texts.add("b" + p + "-" + k);
        }
        yield NestedTestValues.struct(p % 3 == 0 ? null : p % 2 == 0, texts);
      }
      case 2 ->
          p % 2 == 0
              ? NestedTestValues.union(0, p % 11 == 10 ? null : p)
              : NestedTestValues.union(1, "s" + p);
      case 3 -> p % 6 == 5 ? null : NestedTestValues.list("w" + p, p % 4 == 0 ? null : "x" + p);
      case 4 -> {
        if (p % 9 == 8) {
          yield null;
        }
        List<Object> entries = new ArrayList<>();
        for (int k = 0; k < p % 3; k++) {
          entries.add(NestedTestValues.struct("k" + k, p + k));
        }
        yield entries;
      }
      default -> throw new IllegalArgumentException("column " + column);
    };
  }

  /** The value read back: a union whose active value is null reads as null. */
  static Object expected(int column, long p) {
    return column == 2 && p % 2 == 0 && p % 11 == 10 ? null : written(column, p);
  }

  private static ExecutionOptions options() {
    return new ExecutionOptions(1, Duration.ofMinutes(1), Duration.ofSeconds(10));
  }

  @Test
  @Timeout(60)
  void selectedNonzeroBaseRowsAreGatheredOnceIntoCanonicalResultStorage() {
    int base = 5;
    int rows = 1_000;
    MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    NestedSource source = new NestedSource(0, base, rows);
    ResultSetDescriptor descriptor = TestPlans.descriptor(TYPES.size());
    List<DataPos> payloads = new ArrayList<>();
    for (int c = 0; c < TYPES.size(); c++) {
      payloads.add(new DataPos(0, c));
    }
    ResultCollector sink =
        ResultCollector.withTypes(
            1, source, true, NAMES, TYPES, payloads, new int[] {0}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, sink);
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        MemoryScope scope = MemoryScope.create("nested", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options());
      try (ResultBatches.Drained drained = ResultBatches.execute(scheduler, plan, context)) {
        assertEquals(1, drained.batches().size());
        ResultBatch batch = drained.batches().getFirst();
        // INDEXED selection of the even window positions, read at physical row base + position.
        assertEquals(rows / 2, batch.rowCount());
        for (int c = 0; c < TYPES.size(); c++) {
          assertEquals(TYPES.get(c), batch.columnLogicalType(c));
          assertEquals(TYPES.get(c).id(), drained.stream().columnType(c));
          assertEquals(TYPES.get(c), drained.stream().columnLogicalType(c));
          List<Object> actual = NestedTestValues.readAll(batch.nestedView(c));
          for (int row = 0; row < rows / 2; row++) {
            long physical = base + 2L * row;
            assertEquals(expected(c, physical), actual.get(row), NAMES.get(c) + " row " + row);
            boolean parentNull = written(c, physical) == null;
            assertEquals(parentNull, batch.isNull(row, c), NAMES.get(c) + " null " + row);
          }
        }
        long copied = governor.metrics().snapshot().resultCopyBytes();
        long profiled = drained.stream().profile().get(QueryProfile.Metric.BYTES_COPIED, sink.id());
        assertTrue(copied > 0, "nested collection reports its result copies");
        assertEquals(copied, profiled, "the collector profiles exactly the reported copies");

        ResultBatch.Published published = batch.publish();
        assertEquals(copied, governor.metrics().snapshot().resultCopyBytes(), "no export copy");
        assertEquals(
            0,
            governor.metrics().snapshot().compactedBytes(),
            "no hidden compaction or slice copy");
        ResultBatch.PublishedColumn ints = published.columns().getFirst();
        assertEquals(ResultBatch.ColumnForm.NESTED, ints.form());
        NestedPublication.Node root = ints.nodes().getFirst();
        assertEquals(rows / 2, root.length());
        NestedPublication.Buffer offsets = root.buffers().get(1);
        assertEquals(
            0,
            RetainedBytes.getInt(offsets.retain(), offsets.offset()),
            "canonical offsets start at 0");
        for (PublicationRetain retain : published.retains()) {
          retain.close();
        }
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void aFailingLaterColumnRollsBackEveryRetainOfThePublication() {
    ResultHolder holder = ResultBatches.holder(1L << 30);
    int rows = 300;
    List<Object[]> columns = new ArrayList<>();
    for (int c = 0; c < TYPES.size(); c++) {
      Object[] values = new Object[rows];
      for (int r = 0; r < rows; r++) {
        values[r] = written(c, r);
      }
      columns.add(values);
    }
    List<LogicalType> types = new ArrayList<>(List.of(LogicalType.INT64));
    types.addAll(TYPES);
    List<String> names = new ArrayList<>(List.of("id"));
    names.addAll(NAMES);
    Long[] ids = new Long[rows];
    for (int r = 0; r < rows; r++) {
      ids[r] = (long) r;
    }
    columns.addFirst(ids);
    ResultBatch batch = ResultBatches.ofTypes(names, types, List.of(columns), holder).getFirst();
    long reserved = holder.governor().outstandingBytes();
    MemoryMetrics.Snapshot before = holder.governor().metrics().snapshot();
    // A non-canonical store in the last column fails after every earlier column was retained.
    ValueVector last = batch.rows().nestedStore(TYPES.size());
    last.setBaseAndCount(1, rows - 1);
    assertThrows(IllegalArgumentException.class, batch::publish);
    last.setBaseAndCount(0, rows);
    assertEquals(reserved, holder.governor().outstandingBytes());
    MemoryMetrics.Snapshot after = holder.governor().metrics().snapshot();
    assertEquals(before.totalCopiedBytes(), after.totalCopiedBytes(), "no copy reported");
    batch.close();
    holder.release();
    assertTrue(holder.isClosed());
    assertEquals(0, holder.governor().outstandingBytes(), "every partial retain closed");
  }

  @Test
  void everyPublishedNodeIsResultOwnedAndClearedAboveItsLength() {
    ResultHolder holder = ResultBatches.holder(1L << 30);
    int rows = 70;
    List<Object[]> columns = new ArrayList<>();
    for (int c = 0; c < TYPES.size(); c++) {
      Object[] values = new Object[rows];
      for (int r = 0; r < rows; r++) {
        values[r] = written(c, r);
      }
      columns.add(values);
    }
    ResultBatch batch = ResultBatches.ofTypes(NAMES, TYPES, List.of(columns), holder).getFirst();
    ResultBatch.Published published = batch.publish();
    long retainedBytes = 0;
    for (PublicationRetain retain : published.retains()) {
      retainedBytes += retain.buffer().capacity();
    }
    assertTrue(retainedBytes <= holder.governor().outstandingBytes(), "reserved by the result");
    for (ResultBatch.PublishedColumn column : published.columns()) {
      assertNull(column.validity());
      for (NestedPublication.Node node : column.nodes()) {
        if (node.layout().form() == VectorLayout.Form.DENSE_UNION) {
          assertEquals(0, node.nullCount(), "a union has no validity of its own");
          continue;
        }
        NestedPublication.Buffer validity = node.buffers().getFirst();
        long length = node.length();
        if (validity.retain() != null && (length & 7) != 0) {
          byte last =
              RetainedBytes.getByte(validity.retain(), validity.offset() + validity.length() - 1);
          assertEquals(0, (last & 0xFF) >>> (length & 7), "validity tail above " + length);
        }
      }
    }
    batch.close();
    for (PublicationRetain retain : published.retains()) {
      retain.close();
    }
    holder.release();
    assertEquals(0, holder.governor().outstandingBytes());
  }

  @Test
  void aNestedTypeIdWithoutItsChildTypesCannotDefineACollector() {
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    for (LogicalTypeId nested :
        List.of(
            LogicalTypeId.LIST,
            LogicalTypeId.ARRAY,
            LogicalTypeId.STRUCT,
            LogicalTypeId.MAP,
            LogicalTypeId.UNION)) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new ResultCollector(
                  1,
                  null,
                  true,
                  List.of("v"),
                  List.of(nested),
                  List.of(new DataPos(0, 0)),
                  new int[] {0},
                  descriptor));
    }
  }

  /**
   * One batch of every {@link #TYPES} column: physical rows {@code [0, base + rows)} are written,
   * the window is {@code [base, base + rows)}, and the even window positions are selected.
   */
  static final class NestedSource implements PhysicalOperator {
    final int id;
    final int base;
    final int rows;

    NestedSource(int id, int base, int rows) {
      this.id = id;
      this.base = base;
      this.rows = rows;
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
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new TestPlans.NumberSource.Counter();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      AtomicInteger next =
          ((TestPlans.NumberSource.Counter) worker.execution().sharedState(id)).next;
      DataChunk chunk = worker.chunk(0);
      ValueVector[] vectors = new ValueVector[TYPES.size()];
      for (int c = 0; c < vectors.length; c++) {
        vectors[c] =
            ValueVector.allocate(
                NestedVectors.layoutOf(TYPES.get(c)),
                chunk.capacity(),
                chunk.state(),
                worker.governor(),
                worker.scope(),
                0);
        chunk.setVector(c, vectors[c]);
      }
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          if (next.getAndIncrement() > 0) {
            return false;
          }
          chunk.reset(rows);
          for (int c = 0; c < vectors.length; c++) {
            List<Object> values = new ArrayList<>();
            for (int p = 0; p < base + rows; p++) {
              values.add(written(c, p));
            }
            NestedTestValues.write(vectors[c], values);
            vectors[c].setBaseAndCount(base, rows);
          }
          SelectionWriter writer = chunk.selectionWriter();
          MemorySegment positions = writer.beginIndexed(rows, rows / 2);
          for (int i = 0; i < rows / 2; i++) {
            positions.set(NativeLayouts.LE_INT, (long) i << 2, 2 * i);
          }
          writer.publishIndexed(rows / 2);
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "nested";
    }
  }
}
