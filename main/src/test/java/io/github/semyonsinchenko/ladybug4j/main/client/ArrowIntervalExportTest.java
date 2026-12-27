package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.testing.RetainedBytes;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedPublication;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.main.MainContracts;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.management.ManagementFactory;
import java.lang.ref.Cleaner;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.CDataDictionaryProvider;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.IntervalMonthDayNanoVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.IntervalUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * INTERVAL results export as {@code month_day_nano} through a counted conversion of only the
 * INTERVAL value buffers, over internally constructed result batches. Each test ends with the
 * export allocator, the holder and the memory budget back at their baselines.
 */
class ArrowIntervalExportTest {

  private static final LogicalType INTERVAL = LogicalType.of(LogicalTypeId.INTERVAL);
  private static final long LIMIT = Long.MAX_VALUE / 1000;
  private static final long TOO_LARGE = 3_000_000L * 3_600_000_000L;
  private static final Int128 ONE = interval(14, 3, 14_706_500_000L);
  private static final Int128 NEGATIVE = interval(-1, -2, -3);
  private static final Int128 OVERFLOW = interval(0, 0, TOO_LARGE);

  private static final LogicalType NODE =
      LogicalType.node(
          List.of(
              new StructField("_ID", LogicalType.INTERNAL_ID),
              new StructField("_LABEL", LogicalType.STRING),
              new StructField("id", LogicalType.INT64),
              new StructField("span", INTERVAL)));
  private static final LogicalType REL =
      LogicalType.rel(
          List.of(
              new StructField("_SRC", LogicalType.INTERNAL_ID),
              new StructField("_DST", LogicalType.INTERNAL_ID),
              new StructField("_LABEL", LogicalType.STRING),
              new StructField("_ID", LogicalType.INTERNAL_ID),
              new StructField("span", INTERVAL)));

  private MemoryManager memory;
  private ResultHolder holder;
  private long exportAllocatorBaseline;
  private long liveBaseline;

  @BeforeEach
  void openBudget() {
    memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(5));
    holder =
        ResultHolder.create(
            MemoryGovernor.child(
                memory,
                MemoryPool.CLIENT_RESULTS,
                "interval test",
                1L << 30,
                0,
                new MemoryMetrics(),
                SegmentLifetimeMode.RESULT_STREAM_REGION,
                null),
            "interval test");
    exportAllocatorBaseline = ArrowCData.liveBlockBytes();
    liveBaseline = ArrowExport.liveExportCount();
  }

  @AfterEach
  void everythingReturned() {
    if (!holder.isClosed()) {
      holder.release();
    }
    assertTrue(holder.isClosed(), "the export released its holder token");
    assertEquals(0, memory.releaseFailures(), "no release failed");
    assertEquals(liveBaseline, ArrowExport.liveExportCount(), "no export stays live");
    assertEquals(
        exportAllocatorBaseline,
        ArrowCData.liveBlockBytes(),
        "the export allocator returned to its baseline");
    assertEquals(List.of(), memory.close(), "every holder returned its bytes");
  }

  private static Int128 interval(int months, int days, long micros) {
    return new Int128(IntervalMath.word0(months, days), micros);
  }

  private static BigInteger cell(Int128 value) {
    return BigInteger.valueOf(value.high())
        .shiftLeft(64)
        .or(new BigInteger(Long.toUnsignedString(value.low())));
  }

  private static Object[] cells(Int128... values) {
    Object[] out = new Object[values.length];
    for (int i = 0; i < values.length; i++) {
      out[i] = values[i] == null ? null : cell(values[i]);
    }
    return out;
  }

  private ResultStream stream(LogicalType type, List<ResultBatch> batches) {
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    return ArrowExport.resultStream(
        List.of("c"),
        List.of(type),
        left::pollFirst,
        () -> {
          for (ResultBatch batch : left) {
            batch.close();
          }
          left.clear();
        },
        holder,
        memory);
  }

  private List<ResultBatch> batches(LogicalType type, Object[]... columns) {
    List<List<Object[]>> values = new ArrayList<>();
    for (Object[] column : columns) {
      values.add(List.<Object[]>of(column));
    }
    return ResultBatches.ofTypes(List.of("c"), List.of(type), values, holder);
  }

  private static void export(ResultStream reader, ArrowArrayStream stream) {
    ArrowCData.exportStream(reader, ArrowCData.streamStruct(stream.memoryAddress()));
    reader.export().commit();
  }

  private static void assertInterval(
      IntervalMonthDayNanoVector vector, int row, Int128 expected, String what) {
    assertFalse(vector.isNull(row), what);
    long at = (long) row << 4;
    assertEquals(IntervalMath.months(expected.low()), vector.getDataBuffer().getInt(at), what);
    assertEquals(IntervalMath.days(expected.low()), vector.getDataBuffer().getInt(at + 4), what);
    assertEquals(expected.high() * 1000, vector.getDataBuffer().getLong(at + 8), what);
  }

  private void assertRangeFailure(Throwable failure) {
    assertTrue(
        failure.getMessage().contains(MainContracts.ARROW_INTERVAL_RANGE), failure.getMessage());
    assertTrue(failure.getMessage().contains("292 years"), failure.getMessage());
  }

  /** Writes {@code micros} into slot {@code slot} of a leaf and marks the slot valid. */
  private static void plantValidOverflow(NestedPublication.Node leaf, long slot, long micros) {
    NestedPublication.Buffer validity = leaf.buffers().get(0);
    NestedPublication.Buffer values = leaf.buffers().get(1);
    RetainedBytes.setLong(values.retain(), values.offset() + (slot << 4) + 8, micros);
    long at = validity.offset() + (slot >>> 3);
    byte bits = RetainedBytes.getByte(validity.retain(), at);
    RetainedBytes.setByte(validity.retain(), at, bits | (1 << (slot & 7)));
  }

  private static void closeRetains(ResultBatch.Published published) {
    for (PublicationRetain retain : published.retains()) {
      retain.close();
    }
  }

  // 6.1: top level

  @Test
  void theMappingIsMonthDayNanoWithACountedCopyAndTheContractKeepsNativesFormat() {
    ArrowExport.Mapping mapping = ArrowExport.mapping(LogicalTypeId.INTERVAL);
    assertEquals("tin", mapping.format());
    assertEquals(
        new ArrowType.Interval(IntervalUnit.MONTH_DAY_NANO),
        ArrowStreams.arrowField(ArrowCData.Schema.of(mapping.format(), "i")).getType());
    assertEquals(ArrowExport.Copy.INTERVAL_NANOS, mapping.copy());
    assertEquals("tDu", LogicalTypeId.INTERVAL.arrowFormat().format());
  }

  /** Delta scenarios "Interval schema and values" and "Interval conversion is counted". */
  @Test
  void valuesConvertAndTheCopyIsCountedOncePerBatch() throws IOException {
    Int128[] first = {ONE, NEGATIVE, null};
    Int128[] second = {NEGATIVE, ONE, ONE, null, interval(1, 0, 0)};
    List<ResultBatch> batches = batches(INTERVAL, cells(first), cells(second));
    ResultBatch.Published published = batches.getFirst().publish();
    long validity =
        published.columns().getFirst().validity().retain().addressForDiagnostics()
            + published.columns().getFirst().validity().offset();
    long source = published.columns().getFirst().values().segment().address();
    closeRetains(published);
    MemoryMetrics.Snapshot before = holder.governor().metrics().snapshot();
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(INTERVAL, batches), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        assertEquals(
            new ArrowType.Interval(IntervalUnit.MONTH_DAY_NANO),
            root.getSchema().getFields().getFirst().getType());
        IntervalMonthDayNanoVector vector = (IntervalMonthDayNanoVector) root.getVector(0);
        assertTrue(reader.loadNextBatch());
        assertInterval(vector, 0, ONE, "first");
        assertInterval(vector, 1, NEGATIVE, "negative");
        assertTrue(vector.isNull(2));
        assertEquals(validity, vector.getValidityBuffer().memoryAddress(), "the batch's validity");
        assertNotEquals(source, vector.getDataBuffer().memoryAddress(), "an export-owned buffer");
        assertTrue(reader.loadNextBatch());
        assertInterval(vector, 4, interval(1, 0, 0), "second batch");
        assertTrue(vector.isNull(3));
        assertFalse(reader.loadNextBatch());
      }
    }
    MemoryMetrics.Snapshot after = holder.governor().metrics().snapshot();
    long bytes = 16L * (first.length + second.length);
    assertEquals(bytes, after.intervalNanosCopyBytes() - before.intervalNanosCopyBytes());
    assertEquals(before.interopCopyBytes(), after.interopCopyBytes());
    assertEquals(before.decimalWideningCopyBytes(), after.decimalWideningCopyBytes());
    assertEquals(bytes, memory.status().exportCopiedBytes());
    assertEquals(0, memory.status().exportInteropCopyBytes());
  }

  @Test
  void theLargestValuesThatFitExportExactly() throws IOException {
    Int128 top = interval(Integer.MAX_VALUE, Integer.MIN_VALUE, LIMIT);
    Int128 bottom = interval(Integer.MIN_VALUE, Integer.MAX_VALUE, Long.MIN_VALUE / 1000);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(INTERVAL, batches(INTERVAL, cells(top, bottom))), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        assertTrue(reader.loadNextBatch());
        IntervalMonthDayNanoVector vector =
            (IntervalMonthDayNanoVector) reader.getVectorSchemaRoot().getVector(0);
        assertInterval(vector, 0, top, "maximum");
        assertInterval(vector, 1, bottom, "minimum");
      }
    }
  }

  @Test
  void aValueJustPastEitherLimitFailsItsBatch() throws IOException {
    for (long micros : new long[] {LIMIT + 1, -LIMIT - 1, Long.MAX_VALUE, Long.MIN_VALUE}) {
      ResultStream reader = stream(INTERVAL, batches(INTERVAL, cells(ONE, interval(0, 0, micros))));
      try {
        assertRangeFailure(
            assertThrows(ResultStream.StreamException.class, () -> ArrowStreams.produce(reader)));
      } finally {
        reader.export().abandon(true);
        reader.release();
      }
    }
    assertEquals(0, holder.governor().metrics().snapshot().intervalNanosCopyBytes());
    assertEquals(0, memory.status().exportCopiedBytes());
  }

  @Test
  void aNullRowHoldingAnOverflowingValueExports() throws IOException {
    List<ResultBatch> batches = batches(INTERVAL, cells(ONE, null, NEGATIVE));
    ResultBatch.Published published = batches.getFirst().publish();
    ResultBatch.PublishedColumn column = published.columns().getFirst();
    RetainedBytes.setLong(
        column.values().retain(), column.values().offset() + 16 + 8, Long.MIN_VALUE);
    closeRetains(published);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(INTERVAL, batches), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        assertTrue(reader.loadNextBatch());
        IntervalMonthDayNanoVector vector =
            (IntervalMonthDayNanoVector) reader.getVectorSchemaRoot().getVector(0);
        assertInterval(vector, 0, ONE, "before");
        assertTrue(vector.isNull(1));
        assertInterval(vector, 2, NEGATIVE, "after");
      }
    }
  }

  /** Delta scenario "Earlier batches survive", through {@code get_next}. */
  @Test
  void aLaterOverflowLeavesEarlierArraysValid() throws IOException {
    List<ResultBatch> batches =
        batches(INTERVAL, cells(ONE, NEGATIVE), cells(OVERFLOW), cells(ONE));
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        ArrowSchema schema = ArrowSchema.allocateNew(consumer);
        ArrowArray first = ArrowArray.allocateNew(consumer);
        ArrowArray failed = ArrowArray.allocateNew(consumer)) {
      export(stream(INTERVAL, batches), stream);
      stream.getSchema(schema);
      stream.getNext(first);
      assertRangeFailure(assertThrows(IOException.class, () -> stream.getNext(failed)));
      stream.release();
      try (CDataDictionaryProvider provider = new CDataDictionaryProvider()) {
        Schema imported = Data.importSchema(consumer, schema, provider);
        try (VectorSchemaRoot root = VectorSchemaRoot.create(imported, consumer)) {
          Data.importIntoVectorSchemaRoot(consumer, first, root, provider);
          IntervalMonthDayNanoVector vector = (IntervalMonthDayNanoVector) root.getVector(0);
          assertInterval(vector, 0, ONE, "survives");
          assertInterval(vector, 1, NEGATIVE, "survives");
        }
      }
    }
    assertEquals(32, holder.governor().metrics().snapshot().intervalNanosCopyBytes());
  }

  @Test
  void aDeniedConversionBufferFailsItsBatchAndLeaksNothing() throws IOException {
    Object[] column = new Object[2_000];
    Arrays.fill(column, cell(ONE));
    List<ResultBatch> batches = batches(INTERVAL, column);
    MemoryManager tight = new MemoryManager(1L << 30, 64, Duration.ofSeconds(1));
    ResultHolder small =
        ResultHolder.create(
            MemoryGovernor.child(
                tight,
                MemoryPool.CLIENT_RESULTS,
                "tight interval test",
                64,
                0,
                new MemoryMetrics(),
                SegmentLifetimeMode.RESULT_STREAM_REGION,
                null),
            "tight interval test");
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    ResultStream reader =
        ArrowExport.resultStream(
            List.of("c"), List.of(INTERVAL), left::pollFirst, () -> {}, small, tight);
    try {
      assertThrows(ResultStream.StreamException.class, () -> ArrowStreams.produce(reader));
    } finally {
      reader.export().abandon(true);
      reader.release();
      small.release();
    }
    assertTrue(small.isClosed());
    assertEquals(0, small.governor().metrics().snapshot().intervalNanosCopyBytes());
    assertEquals(List.of(), tight.close());
  }

  // 6.2: nested leaves

  private record Shape(String name, LogicalType type, Object value, int leaves) {}

  private static List<Shape> shapes() {
    Object node = NestedTestValues.struct(new InternalId(0, 1), "P", 7L, ONE);
    Object rel =
        NestedTestValues.struct(
            new InternalId(0, 1), new InternalId(0, 2), "R", new InternalId(2, 0), NEGATIVE);
    LogicalType union =
        LogicalType.union(
            List.of(new StructField("x", LogicalType.INT64), new StructField("y", INTERVAL)));
    return List.of(
        new Shape("list", LogicalType.list(INTERVAL), NestedTestValues.list(ONE, NEGATIVE), 1),
        new Shape("array", LogicalType.array(INTERVAL, 2), NestedTestValues.list(ONE, null), 1),
        new Shape(
            "struct",
            LogicalType.struct(
                List.of(
                    new StructField("a", LogicalType.INT64),
                    new StructField("b", INTERVAL),
                    new StructField("c", LogicalType.STRING))),
            NestedTestValues.struct(1L, ONE, "x"),
            1),
        new Shape(
            "map",
            LogicalType.map(LogicalType.STRING, INTERVAL),
            NestedTestValues.list(NestedTestValues.struct("k", ONE)),
            1),
        new Shape("union", union, NestedTestValues.union(1, ONE), 1),
        new Shape("node", NODE, node, 1),
        new Shape("rel", REL, rel, 1),
        new Shape(
            "path",
            LogicalType.recursiveRel(NODE, REL),
            NestedTestValues.struct(NestedTestValues.list(node), NestedTestValues.list(rel)),
            2));
  }

  /** Every buffer but an INTERVAL leaf's values keeps its address; those are export-owned. */
  @Test
  void onlyIntervalLeafValueBuffersAreReplaced() {
    for (Shape shape : shapes()) {
      List<ResultBatch> batches = batches(shape.type(), rows(shape));
      ResultBatch.Published published = batches.getFirst().publish();
      List<NestedPublication.Node> original = published.columns().getFirst().nodes();
      long[][] addresses = new long[original.size()][];
      for (int n = 0; n < addresses.length; n++) {
        List<NestedPublication.Buffer> buffers = original.get(n).buffers();
        addresses[n] = new long[buffers.size()];
        for (int b = 0; b < addresses[n].length; b++) {
          addresses[n][b] = address(buffers.get(b));
        }
      }
      closeRetains(published);
      long copiedBefore = holder.governor().metrics().snapshot().intervalNanosCopyBytes();
      ResultStream reader = stream(shape.type(), batches);
      ExportedResult.Batch batch = reader.export().begin();
      try {
        List<NestedPublication.Node> exported =
            reader.export().source().next(batch).columns().getFirst().nodes();
        assertEquals(addresses.length, exported.size(), shape.name());
        int replaced = 0;
        long bytes = 0;
        for (int n = 0; n < addresses.length; n++) {
          NestedPublication.Node node = exported.get(n);
          boolean leaf =
              node.layout().form() == VectorLayout.Form.FIXED_WIDTH
                  && node.layout().byteWidth() == 16;
          for (int b = 0; b < addresses[n].length; b++) {
            long actual = address(node.buffers().get(b));
            if (leaf && b == 1) {
              assertNotEquals(addresses[n][b], actual, shape.name() + " leaf " + n);
              replaced++;
              bytes += node.length() << 4;
            } else {
              assertEquals(addresses[n][b], actual, shape.name() + " node " + n + " buffer " + b);
            }
          }
        }
        assertEquals(shape.leaves(), replaced, shape.name());
        assertEquals(
            bytes,
            holder.governor().metrics().snapshot().intervalNanosCopyBytes() - copiedBefore,
            shape.name());
      } finally {
        batch.built();
        reader.export().abandon(true);
        try {
          reader.release();
        } catch (Exception failure) {
          throw new AssertionError(failure);
        }
      }
    }
    assertEquals(0, memory.status().exportInteropCopyBytes());
  }

  /** The shape's value and a null row; graph values carry non-nullable IDs, so no null row. */
  private static Object[] rows(Shape shape) {
    return switch (shape.name()) {
      case "node", "rel", "path" -> new Object[] {shape.value()};
      default -> new Object[] {shape.value(), null};
    };
  }

  private static Object[] reversed(Object[] rows) {
    Object[] out = rows.clone();
    Collections.reverse(Arrays.asList(out));
    return out;
  }

  private static long address(NestedPublication.Buffer buffer) {
    return buffer.retain() == null ? 0 : buffer.retain().addressForDiagnostics() + buffer.offset();
  }

  @Test
  void everyNestedShapeRoundTripsThroughTheCInterface() throws IOException {
    for (Shape shape : shapes()) {
      try (BufferAllocator consumer = new RootAllocator();
          ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
        export(stream(shape.type(), batches(shape.type(), rows(shape))), stream);
        try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
          assertTrue(reader.loadNextBatch(), shape.name());
          List<IntervalMonthDayNanoVector> leaves = new ArrayList<>();
          collect(reader.getVectorSchemaRoot().getVector(0), leaves);
          assertEquals(shape.leaves(), leaves.size(), shape.name());
          Int128 expected = shape.name().equals("rel") ? NEGATIVE : ONE;
          assertInterval(leaves.getFirst(), 0, expected, shape.name());
          // A dense union has no validity buffer, and graph values have no null test row.
          if (rows(shape).length > 1 && !shape.name().equals("union")) {
            assertTrue(reader.getVectorSchemaRoot().getVector(0).isNull(1), shape.name());
          }
        }
      }
    }
  }

  private static void collect(FieldVector vector, List<IntervalMonthDayNanoVector> out) {
    if (vector instanceof IntervalMonthDayNanoVector leaf) {
      out.add(leaf);
    }
    for (FieldVector child : vector.getChildrenFromFields()) {
      collect(child, out);
    }
  }

  @Test
  void aVisibleNestedOverflowFailsInEveryShape() throws IOException {
    Object node = NestedTestValues.struct(new InternalId(0, 1), "P", 7L, OVERFLOW);
    Object rel =
        NestedTestValues.struct(
            new InternalId(0, 1), new InternalId(0, 2), "R", new InternalId(2, 0), OVERFLOW);
    LogicalType union =
        LogicalType.union(
            List.of(new StructField("x", LogicalType.INT64), new StructField("y", INTERVAL)));
    List<Shape> failing =
        List.of(
            new Shape("list", LogicalType.list(INTERVAL), NestedTestValues.list(ONE, OVERFLOW), 1),
            new Shape(
                "array", LogicalType.array(INTERVAL, 2), NestedTestValues.list(ONE, OVERFLOW), 1),
            new Shape(
                "struct",
                LogicalType.struct(List.of(new StructField("a", INTERVAL))),
                NestedTestValues.struct(OVERFLOW),
                1),
            new Shape(
                "map",
                LogicalType.map(LogicalType.STRING, INTERVAL),
                NestedTestValues.list(NestedTestValues.struct("k", OVERFLOW)),
                1),
            new Shape("union", union, NestedTestValues.union(1, OVERFLOW), 1),
            new Shape("node", NODE, node, 1),
            new Shape("rel", REL, rel, 1),
            new Shape(
                "path",
                LogicalType.recursiveRel(NODE, REL),
                NestedTestValues.struct(NestedTestValues.list(node), NestedTestValues.list(rel)),
                2));
    for (Shape shape : failing) {
      ResultStream reader = stream(shape.type(), batches(shape.type(), reversed(rows(shape))));
      try {
        assertRangeFailure(
            assertThrows(ResultStream.StreamException.class, () -> ArrowStreams.produce(reader)));
      } finally {
        reader.export().abandon(true);
        reader.release();
      }
    }
    assertEquals(0, holder.governor().metrics().snapshot().intervalNanosCopyBytes());
  }

  /** Delta scenario "Null slot bytes are ignored", below each kind of hiding parent. */
  @Test
  void anOverflowBelowANullParentOrInAnUnusedSlotNeverFails() throws IOException {
    LogicalType struct = LogicalType.struct(List.of(new StructField("a", INTERVAL)));
    LogicalType array = LogicalType.array(INTERVAL, 2);
    LogicalType listOfStruct = LogicalType.list(struct);
    LogicalType union =
        LogicalType.union(
            List.of(new StructField("x", LogicalType.INT64), new StructField("y", INTERVAL)));
    assertOverflowHidden(struct, new Object[] {NestedTestValues.struct(ONE), null}, 1, 1);
    assertOverflowHidden(array, new Object[] {NestedTestValues.list(ONE, ONE), null}, 1, 2);
    assertOverflowHidden(array, new Object[] {NestedTestValues.list(ONE, ONE), null}, 1, 3);
    // The struct element at list position 1 is null, so its leaf slot is hidden.
    assertOverflowHidden(
        listOfStruct,
        new Object[] {NestedTestValues.list(NestedTestValues.struct(ONE), null)},
        2,
        1);
    // The active member value of the second union row is null, and its slot holds the bytes.
    assertOverflowHidden(
        union,
        new Object[] {NestedTestValues.union(1, ONE), NestedTestValues.union(1, null)},
        2,
        1);
  }

  private void assertOverflowHidden(LogicalType type, Object[] values, int leafNode, long slot)
      throws IOException {
    List<ResultBatch> batches = batches(type, values);
    ResultBatch.Published published = batches.getFirst().publish();
    List<NestedPublication.Node> nodes = published.columns().getFirst().nodes();
    if (type.id() == LogicalTypeId.UNION) {
      NestedPublication.Buffer leafValues = nodes.get(leafNode).buffers().get(1);
      RetainedBytes.setLong(
          leafValues.retain(), leafValues.offset() + (slot << 4) + 8, Long.MIN_VALUE);
    } else {
      plantValidOverflow(nodes.get(leafNode), slot, Long.MIN_VALUE);
    }
    closeRetains(published);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(type, batches), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        assertTrue(reader.loadNextBatch(), type.toString());
        assertEquals(values.length, reader.getVectorSchemaRoot().getRowCount());
      }
    }
  }

  @Test
  void aListWithAnEmptyLeafRangeExports() throws IOException {
    LogicalType list = LogicalType.list(INTERVAL);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(list, batches(list, new Object[] {NestedTestValues.list(), null})), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        assertTrue(reader.loadNextBatch());
        ListVector vector = (ListVector) reader.getVectorSchemaRoot().getVector(0);
        assertFalse(vector.isNull(0));
        assertEquals(vector.getElementStartIndex(0), vector.getElementEndIndex(0));
        assertTrue(vector.isNull(1));
      }
    }
  }

  // Allocation

  @Tag("allocation")
  @Test
  void aWarmedIntervalBatchAllocatesAConstantAndOneConversionBuffer() throws IOException {
    assertSteady(INTERVAL, row -> cell(interval((int) row, 1, row)), 2);
  }

  @Tag("allocation")
  @Test
  void aWarmedNestedIntervalBatchAllocatesAConstantAndOneBufferPerLeaf() throws IOException {
    LogicalType type =
        LogicalType.struct(
            List.of(
                new StructField("a", LogicalType.list(INTERVAL)), new StructField("b", INTERVAL)));
    assertSteady(
        type,
        row ->
            NestedTestValues.struct(
                NestedTestValues.list(interval(1, 2, row), interval(3, 4, row)),
                interval(5, 6, row)),
        5);
  }

  private interface RowValue {
    Object at(long row);
  }

  private void assertSteady(LogicalType type, RowValue value, int schemaNodes) throws IOException {
    long few = heapBytesPerBatch(type, value, 1_024, 24);
    long many = heapBytesPerBatch(type, value, 16_384, 12);
    String measured = "1,024 rows: " + few + " B/batch, 16,384 rows: " + many + " B/batch";
    assertTrue(Math.abs(few - many) <= ArrowNestedExportTest.BATCH_BYTES_TOLERANCE, measured);
    long budget = ArrowNestedExportTest.BATCH_BYTES_PER_SCHEMA_NODE * schemaNodes;
    assertTrue(few <= budget && many <= budget, measured + ", budget " + budget);
  }

  private long heapBytesPerBatch(LogicalType type, RowValue value, int rows, int count)
      throws IOException {
    Object[][] columns = new Object[count][];
    for (int b = 0; b < count; b++) {
      columns[b] = new Object[rows];
      for (int r = 0; r < rows; r++) {
        columns[b][r] = value.at((long) b * rows + r);
      }
    }
    ResultStream reader = stream(type, batches(type, columns));
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long thread = Thread.currentThread().threadId();
    long[] perBatch = new long[count];
    int leaves = countLeaves(type);
    MemoryMetrics metrics = holder.governor().metrics();
    try {
      for (int b = 0; b < count; b++) {
        long owners = metrics.snapshot().ownersAllocated();
        long arenasBefore = metrics.snapshot().arenasCreated();
        long before = threads.getThreadAllocatedBytes(thread);
        assertTrue(ArrowStreams.produce(reader));
        perBatch[b] = threads.getThreadAllocatedBytes(thread) - before;
        if (b > 0) {
          assertEquals(
              leaves, metrics.snapshot().ownersAllocated() - owners, "one buffer per leaf");
          assertTrue(metrics.snapshot().arenasCreated() - arenasBefore <= leaves, "no extra arena");
        }
      }
      assertFalse(ArrowStreams.produce(reader));
    } finally {
      reader.export().abandon(true);
      reader.release();
    }
    long[] steady = Arrays.copyOfRange(perBatch, count / 2, count);
    Arrays.sort(steady);
    return steady[steady.length / 2];
  }

  private static int countLeaves(LogicalType type) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> countLeaves(list.child());
      case LogicalType.ArrayTypeInfo array -> countLeaves(array.child());
      case LogicalType.StructTypeInfo struct -> {
        int leaves = 0;
        for (StructField field : struct.fields()) {
          leaves += countLeaves(field.type());
        }
        yield leaves;
      }
      case LogicalType.DecimalTypeInfo decimal -> 0;
      case LogicalType.None none -> type.id() == LogicalTypeId.INTERVAL ? 1 : 0;
    };
  }

  // 6.3: ownership

  private static final LogicalType MIXED =
      LogicalType.struct(
          List.of(
              new StructField("n", LogicalType.INT64),
              new StructField("spans", LogicalType.list(INTERVAL))));

  private Object[][] mixedColumns(int batches, int rows) {
    Object[][] columns = new Object[batches][];
    for (int b = 0; b < batches; b++) {
      columns[b] = new Object[rows];
      for (int r = 0; r < rows; r++) {
        long value = (long) b * rows + r;
        columns[b][r] =
            value % 7 == 6
                ? null
                : NestedTestValues.struct(
                    value, NestedTestValues.list(interval(1, 2, value), interval(3, 4, -value)));
      }
    }
    return columns;
  }

  private List<ArrowArray> takeArrays(BufferAllocator consumer, ArrowArrayStream stream, int atMost)
      throws IOException {
    List<ArrowArray> arrays = new ArrayList<>();
    while (arrays.size() < atMost) {
      ArrowArray array = ArrowArray.allocateNew(consumer);
      stream.getNext(array);
      if (array.snapshot().release == 0) {
        array.close();
        break;
      }
      arrays.add(array);
    }
    return arrays;
  }

  private void assertClientBytesReturned() {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (ArrowExport.liveExportCount() != liveBaseline) {
      assertTrue(System.nanoTime() < deadline, "an export stayed live");
      Thread.onSpinWait();
    }
    assertEquals(liveBaseline, ArrowExport.liveExportCount());
  }

  @Test
  @Timeout(60)
  void arraysReleasedInReverseOrderReturnEveryByte() throws IOException {
    for (LogicalType type : List.of(INTERVAL, MIXED)) {
      Object[][] columns =
          type == INTERVAL
              ? new Object[][] {cells(ONE, null), cells(NEGATIVE, ONE), cells(ONE)}
              : mixedColumns(3, 40);
      try (BufferAllocator consumer = new RootAllocator();
          ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
        export(stream(type, batches(type, columns)), stream);
        List<ArrowArray> arrays = takeArrays(consumer, stream, Integer.MAX_VALUE);
        assertEquals(3, arrays.size());
        stream.release();
        Collections.reverse(arrays);
        for (ArrowArray array : arrays) {
          assertTrue(holder.governor().outstandingBytes() > 0, "held until the last release");
          array.release();
          array.close();
        }
      }
      assertClientBytesReturned();
    }
  }

  @Test
  @Timeout(60)
  void nativeThreadsTheJvmNeverAttachedReleaseEveryArray() throws Throwable {
    Linker linker = Linker.nativeLinker();
    SymbolLookup libc = linker.defaultLookup();
    MethodHandle create =
        linker.downcallHandle(
            libc.find("pthread_create").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
    MethodHandle timedJoin =
        linker.downcallHandle(
            libc.find("pthread_timedjoin_np").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        Arena arena = Arena.ofConfined()) {
      export(stream(MIXED, batches(MIXED, mixedColumns(6, 30))), stream);
      List<ArrowArray> arrays = takeArrays(consumer, stream, Integer.MAX_VALUE);
      assertEquals(6, arrays.size());
      stream.release();
      for (ArrowArray array : arrays) {
        // struct ArrowArray: five int64 fields, buffers, children, dictionary, then release.
        MemorySegment struct = MemorySegment.ofAddress(array.memoryAddress()).reinterpret(80);
        MemorySegment release = struct.get(ValueLayout.ADDRESS, 64);
        MemorySegment thread = arena.allocate(ValueLayout.JAVA_LONG);
        // void (*)(struct ArrowArray*) is called like void* (*)(void*) on x86-64 System V.
        assertEquals(0, (int) create.invokeExact(thread, MemorySegment.NULL, release, struct));
        MemorySegment deadline = arena.allocate(16);
        long now = System.currentTimeMillis();
        deadline.set(ValueLayout.JAVA_LONG, 0, now / 1000 + 20);
        deadline.set(ValueLayout.JAVA_LONG, 8, (now % 1000) * 1_000_000);
        int joined =
            (int)
                timedJoin.invokeExact(
                    thread.get(ValueLayout.JAVA_LONG, 0), MemorySegment.NULL, deadline);
        assertEquals(0, joined, "pthread_timedjoin_np");
        assertEquals(0, array.snapshot().release, "the native thread released the array");
        array.close();
      }
    }
    assertClientBytesReturned();
  }

  @Test
  @Timeout(90)
  void garbageCollectionDrivenReleasesReturnEveryByte() throws Exception {
    Cleaner cleaner = Cleaner.create();
    AtomicInteger released = new AtomicInteger();
    int count;
    try (BufferAllocator consumer = new RootAllocator()) {
      {
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        export(stream(MIXED, batches(MIXED, mixedColumns(4, 30))), stream);
        List<ArrowArray> arrays = takeArrays(consumer, stream, Integer.MAX_VALUE);
        count = arrays.size() + 1;
        for (ArrowArray array : arrays) {
          registerRelease(
              cleaner,
              new Object(),
              () -> {
                array.release();
                array.close();
              },
              released);
        }
        registerRelease(
            cleaner,
            new Object(),
            () -> {
              stream.release();
              stream.close();
            },
            released);
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (released.get() < count) {
        assertTrue(System.nanoTime() < deadline, "the collector never released every structure");
        System.gc();
        Thread.sleep(10);
      }
    }
    assertClientBytesReturned();
  }

  private static void registerRelease(
      Cleaner cleaner, Object owner, Runnable release, AtomicInteger released) {
    cleaner.register(
        owner,
        () -> {
          release.run();
          released.incrementAndGet();
        });
  }

  /**
   * A source that fails the way a cancelled query does while arrays are live: the failing request
   * reports the diagnostic, unproduced batches close at the stream's release, and arrays handed out
   * earlier stay valid until their own release.
   */
  @Test
  @Timeout(60)
  void cancellationBetweenBatchesKeepsHandedOutArraysAndFreesTheRest() throws Exception {
    Deque<ResultBatch> left = new ArrayDeque<>(batches(MIXED, mixedColumns(5, 30)));
    AtomicBoolean cancelled = new AtomicBoolean();
    Supplier<ResultBatch> next =
        () -> {
          if (cancelled.get()) {
            throw new ClientException(ClientErrorCodes.INVALID_STATE, "query cancelled");
          }
          return left.pollFirst();
        };
    ResultStream reader =
        ArrowExport.resultStream(
            List.of("c"),
            List.of(MIXED),
            next,
            () -> {
              for (ResultBatch batch : left) {
                batch.close();
              }
              left.clear();
            },
            holder,
            memory);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(reader, stream);
      List<ArrowArray> arrays = takeArrays(consumer, stream, 2);
      cancelled.set(true);
      try (ArrowArray failed = ArrowArray.allocateNew(consumer)) {
        IOException failure = assertThrows(IOException.class, () -> stream.getNext(failed));
        assertTrue(failure.getMessage().contains("query cancelled"), failure.getMessage());
      }
      stream.release();
      assertTrue(left.isEmpty(), "the stream's release closed the unproduced batches");
      assertTrue(holder.governor().outstandingBytes() > 0, "live arrays keep their bytes");
      for (ArrowArray array : arrays) {
        array.release();
        array.close();
      }
    }
    assertClientBytesReturned();
  }

  /** An overflow in a later batch, with arrays released after it, from another thread. */
  @Test
  @Timeout(60)
  void anOverflowInALaterBatchFreesItsBufferAndLeavesReleasesWorking() throws Exception {
    LogicalType list = LogicalType.list(INTERVAL);
    Object[] good = {NestedTestValues.list(ONE, NEGATIVE), null};
    Object[] bad = {NestedTestValues.list(ONE, OVERFLOW)};
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(list, batches(list, good, good, bad, good)), stream);
      List<ArrowArray> arrays = takeArrays(consumer, stream, 2);
      assertEquals(2, arrays.size());
      long copied = holder.governor().metrics().snapshot().intervalNanosCopyBytes();
      try (ArrowArray failed = ArrowArray.allocateNew(consumer)) {
        assertRangeFailure(assertThrows(IOException.class, () -> stream.getNext(failed)));
      }
      assertEquals(copied, holder.governor().metrics().snapshot().intervalNanosCopyBytes());
      stream.release();
      Thread releaser =
          new Thread(
              () -> {
                for (ArrowArray array : arrays) {
                  array.release();
                  array.close();
                }
              });
      releaser.start();
      releaser.join(TimeUnit.SECONDS.toMillis(20));
      assertFalse(releaser.isAlive(), "the release returned");
    }
    assertClientBytesReturned();
  }
}
