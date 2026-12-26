package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.ArrowForeignViews;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import io.github.semyonsinchenko.ladybug4j.processor.sort.SortRun;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The byte-comparable key records and the sorted run's Arrow-shaped columns: unsigned comparison of
 * encoded records gives the specified order, and a sealed run's payload and weight columns read as
 * Arrow vectors without a copy.
 */
@Timeout(60)
class SortRunTest {

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
  private final MemoryScope scope = MemoryScope.create("sort-run-test", ScopeRole.QUERY);
  private final List<AutoCloseable> open = new ArrayList<>();

  @AfterEach
  void close() throws Exception {
    for (AutoCloseable closeable : open.reversed()) {
      closeable.close();
    }
    scope.close();
  }

  /** One vector of {@code type} holding {@code values}, published as rows {@code [0, n)}. */
  private VectorView column(LogicalTypeId type, Object... values) {
    DataChunk chunk = DataChunk.create(Math.max(1, values.length), governor, scope);
    open.add(chunk);
    ValueVector vector =
        ValueVector.allocate(
            AggregateTestPlans.layout(type), chunk.capacity(), chunk.state(), governor, scope);
    chunk.setVector(0, vector);
    chunk.reset(values.length);
    if (type == LogicalTypeId.STRING) {
      for (int r = 0; r < values.length; r++) {
        byte[] bytes = values[r] == null ? new byte[0] : ((String) values[r]).getBytes(UTF8);
        vector.appendUtf8(r, bytes);
      }
    }
    VectorView view = vector.openWriteView(0, values.length);
    for (int r = 0; r < values.length; r++) {
      Object value = values[r];
      if (value == null) {
        view.setNull(r);
        continue;
      }
      view.setValid(r);
      switch (type) {
        case INT64 -> view.setLong(r, (Long) value);
        case DATE -> view.setInt(r, (Integer) value);
        case BOOL -> view.setBoolean(r, (Boolean) value);
        case STRING -> {}
        default -> throw new AssertionError(type);
      }
    }
    chunk.selectAll(values.length);
    return vector.view();
  }

  private static final java.nio.charset.Charset UTF8 = StandardCharsets.UTF_8;

  private static int[] identity(int count) {
    int[] positions = new int[count];
    for (int i = 0; i < count; i++) {
      positions[i] = i;
    }
    return positions;
  }

  /**
   * The order of the rows whose keys are {@code columns}: encodes them and sorts row indexes by
   * unsigned comparison of their records, ties by index.
   */
  private static List<Integer> encodedOrder(OrderKeys keys, VectorView... columns) {
    int count = columns[0].count();
    MemorySegment records = MemorySegment.ofArray(new byte[count * keys.recordBytes()]);
    for (int k = 0; k < columns.length; k++) {
      keys.encode(k, columns[k], identity(count), count, records, 0);
    }
    List<Integer> order = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      order.add(i);
    }
    order.sort(
        (a, b) -> {
          long aAt = (long) a * keys.recordBytes();
          long bAt = (long) b * keys.recordBytes();
          long mismatch =
              MemorySegment.mismatch(
                  records, aAt, aAt + keys.keyBytes(), records, bAt, bAt + keys.keyBytes());
          if (mismatch < 0) {
            return Integer.compare(a, b);
          }
          return Integer.compare(
              Byte.toUnsignedInt(
                  records.get(java.lang.foreign.ValueLayout.JAVA_BYTE, aAt + mismatch)),
              Byte.toUnsignedInt(
                  records.get(java.lang.foreign.ValueLayout.JAVA_BYTE, bAt + mismatch)));
        });
    return order;
  }

  private static OrderKeys keys(List<ValueForm> kinds, Boolean... descending) {
    return new OrderKeys(kinds, List.of(descending), new int[kinds.size()]);
  }

  @Test
  void mixedDirections() {
    VectorView first = column(LogicalTypeId.INT64, 1L, 2L, 1L, 2L);
    VectorView second = column(LogicalTypeId.STRING, "b", "a", "a", "b");
    assertEquals(
        List.of(0, 2, 3, 1),
        encodedOrder(keys(List.of(ValueForm.FIXED_8, ValueForm.UTF8), false, true), first, second));
  }

  @Test
  void everyKeyType() {
    // Rows differ in exactly one key each from row 0; the first differing key decides.
    VectorView bools = column(LogicalTypeId.BOOL, true, true, true, true, false);
    VectorView longs = column(LogicalTypeId.INT64, 5L, 5L, 5L, 4L, 5L);
    VectorView dates = column(LogicalTypeId.DATE, 7, 7, 6, 7, 7);
    VectorView strings = column(LogicalTypeId.STRING, "m", "l", "m", "m", "m");
    OrderKeys keys =
        keys(
            List.of(ValueForm.BOOLEAN, ValueForm.FIXED_8, ValueForm.FIXED_4, ValueForm.UTF8),
            false,
            false,
            false,
            false);
    assertEquals(List.of(4, 3, 2, 1, 0), encodedOrder(keys, bools, longs, dates, strings));
  }

  @Test
  void nullEqualForALaterKey() {
    VectorView first = column(LogicalTypeId.INT64, null, null, 5L);
    VectorView second = column(LogicalTypeId.INT64, 2L, 1L, 0L);
    assertEquals(
        List.of(2, 1, 0),
        encodedOrder(
            keys(List.of(ValueForm.FIXED_8, ValueForm.FIXED_8), false, false), first, second));
  }

  @Test
  void nullsLastAscendingAndFirstDescendingForEveryType() {
    Object[][] values = {
      {LogicalTypeId.BOOL, ValueForm.BOOLEAN, true, false},
      {LogicalTypeId.INT64, ValueForm.FIXED_8, Long.MAX_VALUE, Long.MIN_VALUE},
      {LogicalTypeId.DATE, ValueForm.FIXED_4, Integer.MAX_VALUE, Integer.MIN_VALUE},
      {LogicalTypeId.STRING, ValueForm.UTF8, "ÿÿ", ""},
    };
    for (Object[] type : values) {
      VectorView column = column((LogicalTypeId) type[0], type[2], null, type[3]);
      ValueForm kind = (ValueForm) type[1];
      assertEquals(List.of(2, 0, 1), encodedOrder(keys(List.of(kind), false), column), kind + "");
      assertEquals(List.of(1, 0, 2), encodedOrder(keys(List.of(kind), true), column), kind + "");
    }
  }

  @Test
  void integerAndDateExtremesOrderNumerically() {
    VectorView longs =
        column(
            LogicalTypeId.INT64, 0L, Long.MAX_VALUE, -1L, Long.MIN_VALUE, 1L, Long.MIN_VALUE + 1);
    assertEquals(
        List.of(3, 5, 2, 0, 4, 1), encodedOrder(keys(List.of(ValueForm.FIXED_8), false), longs));
    VectorView dates = column(LogicalTypeId.DATE, 0, Integer.MAX_VALUE, -1, Integer.MIN_VALUE, 1);
    assertEquals(
        List.of(3, 2, 0, 4, 1), encodedOrder(keys(List.of(ValueForm.FIXED_4), false), dates));
    assertEquals(
        List.of(1, 4, 0, 2, 3), encodedOrder(keys(List.of(ValueForm.FIXED_4), true), dates));
  }

  @Test
  void stringPrefixesTrailingZerosAndTheLengthByte() {
    String twelve = "abcdefghijkl";
    VectorView strings =
        column(LogicalTypeId.STRING, "\0", "", "a\0", "a", twelve + "m", twelve, "abcdefghijk");
    // "" < "\0", "a" < "a\0", and the 12-byte string precedes its 13-byte extension.
    assertEquals(
        List.of(1, 0, 3, 2, 6, 5, 4), encodedOrder(keys(List.of(ValueForm.UTF8), false), strings));
    assertEquals(
        List.of(4, 5, 6, 2, 3, 0, 1), encodedOrder(keys(List.of(ValueForm.UTF8), true), strings));
  }

  @Test
  void longStringsWithEqualPrefixesNeedTheFullComparison() {
    String prefix = "abcdefghijklmno";
    VectorView strings = column(LogicalTypeId.STRING, prefix + "AAAAB", prefix + "AAAAA");
    OrderKeys keys = keys(List.of(ValueForm.UTF8), false);
    MemorySegment records = MemorySegment.ofArray(new byte[2 * keys.recordBytes()]);
    keys.encode(0, strings, identity(2), 2, records, 0);
    assertTrue(keys.isLongString(records, 0, 0));
    assertEquals(
        -1,
        MemorySegment.mismatch(
            records,
            0,
            keys.keyBytes(),
            records,
            keys.recordBytes(),
            keys.recordBytes() + keys.keyBytes()),
        "equal encodings");
  }

  // ---------------------------------------------------------------------------------------------
  // Task 2.1: a sealed run's columns as Arrow vectors.

  @Test
  void runColumnsReadAsArrow() throws Exception {
    Object[] numbers = {30L, null, 10L, 20L, 40L};
    Object[] names = {"thirty", "null", "ten", "twenty-and-more-than-twelve", null};
    VectorView keyColumn = column(LogicalTypeId.INT64, numbers);
    VectorView nameColumn = column(LogicalTypeId.STRING, names);
    OrderKeys keys = new OrderKeys(List.of(ValueForm.FIXED_8), List.of(false), new int[] {0});
    List<VectorLayout> layouts = List.of(VectorLayout.fixedWidth(8, true), VectorLayout.utf8(true));
    long copiedBefore;
    try (SortRun run =
            new SortRun(
                keys,
                layouts,
                List.of(),
                governor,
                scope.createChild("run", ScopeRole.SINK),
                Limits.DEFAULT_VECTOR_CAPACITY);
        BufferAllocator allocator = new RootAllocator()) {
      int count = numbers.length;
      int[] positions = identity(count);
      MemorySegment records = run.reserve(count);
      keys.encode(0, keyColumn, positions, count, records, 0);
      run.payloads.append(
          new VectorView[] {keyColumn, nameColumn},
          new int[] {0, 0},
          new int[][] {positions},
          count);
      run.commit(count, 3);
      run.sort(() -> {});
      run.releaseScratch();
      copiedBefore = governor.metrics().snapshot().totalCopiedBytes();
      AtomicInteger releases = new AtomicInteger();
      List<PublicationRetain> retains = new ArrayList<>();
      try (BigIntVector numberVector = new BigIntVector("number", allocator);
          LargeVarCharVector nameVector = new LargeVarCharVector("name", allocator);
          BigIntVector weightVector = new BigIntVector("weight", allocator)) {
        load(numberVector, run.payloads, 0, count, retains, allocator, releases);
        loadStrings(nameVector, run.payloads, 1, count, retains, allocator, releases);
        PublicationRetain weights = run.retainWeights();
        retains.add(weights);
        ArrowBuf weightView =
            ArrowForeignViews.view(weights, allocator, 0, count * 8L, releases::incrementAndGet);
        weightVector.loadFieldBuffers(
            new ArrowFieldNode(count, 0), List.of(allocator.getEmpty(), weightView));
        weightView.close();
        List<String> sorted = new ArrayList<>();
        for (int i = 0; i < count; i++) {
          int row = (int) keys.rowNumber(run.records(), i);
          sorted.add(
              (numberVector.isNull(row) ? "null" : Long.toString(numberVector.get(row)))
                  + "|"
                  + (nameVector.isNull(row)
                      ? "null"
                      : new String(nameVector.get(row), StandardCharsets.UTF_8))
                  + "|"
                  + weightVector.get(row));
        }
        assertEquals(
            List.of(
                "10|ten|3",
                "20|twenty-and-more-than-twelve|3",
                "30|thirty|3",
                "40|null|3",
                "null|null|3"),
            sorted);
      } finally {
        for (PublicationRetain retain : retains) {
          retain.close();
        }
      }
      assertTrue(releases.get() > 0, "every view released through Arrow");
      assertEquals(copiedBefore, governor.metrics().snapshot().totalCopiedBytes(), "no copy");
    }
  }

  private static void load(
      BigIntVector vector,
      RowBuffer buffer,
      int column,
      int count,
      List<PublicationRetain> retains,
      BufferAllocator allocator,
      AtomicInteger releases) {
    RowBuffer.Published validity = buffer.retainForPublication(column, RowBuffer.Part.VALIDITY);
    retains.add(validity.retain());
    RowBuffer.Published values = buffer.retainForPublication(column, RowBuffer.Part.VALUES);
    retains.add(values.retain());
    int nulls = 0;
    for (int row = 0; row < count; row++) {
      nulls += buffer.isNull(row, column) ? 1 : 0;
    }
    ArrowBuf validityView =
        ArrowForeignViews.view(
            validity.retain(),
            allocator,
            validity.offset(),
            (count + 7) / 8,
            releases::incrementAndGet);
    ArrowBuf valueView =
        ArrowForeignViews.view(
            values.retain(), allocator, values.offset(), count * 8L, releases::incrementAndGet);
    vector.loadFieldBuffers(new ArrowFieldNode(count, nulls), List.of(validityView, valueView));
    validityView.close();
    valueView.close();
  }

  private static void loadStrings(
      LargeVarCharVector vector,
      RowBuffer buffer,
      int column,
      int count,
      List<PublicationRetain> retains,
      BufferAllocator allocator,
      AtomicInteger releases) {
    RowBuffer.Published validity = buffer.retainForPublication(column, RowBuffer.Part.VALIDITY);
    retains.add(validity.retain());
    RowBuffer.Published offsets = buffer.retainForPublication(column, RowBuffer.Part.OFFSETS);
    retains.add(offsets.retain());
    RowBuffer.Published bytes = buffer.retainForPublication(column, RowBuffer.Part.BYTES);
    retains.add(bytes.retain());
    int nulls = 0;
    for (int row = 0; row < count; row++) {
      nulls += buffer.isNull(row, column) ? 1 : 0;
    }
    ArrowBuf validityView =
        ArrowForeignViews.view(
            validity.retain(),
            allocator,
            validity.offset(),
            (count + 7) / 8,
            releases::incrementAndGet);
    ArrowBuf offsetView =
        ArrowForeignViews.view(
            offsets.retain(),
            allocator,
            offsets.offset(),
            (count + 1) * 8L,
            releases::incrementAndGet);
    ArrowBuf byteView =
        ArrowForeignViews.view(
            bytes.retain(),
            allocator,
            bytes.offset(),
            buffer.stringBytes(column),
            releases::incrementAndGet);
    vector.loadFieldBuffers(
        new ArrowFieldNode(count, nulls), List.of(validityView, offsetView, byteView));
    validityView.close();
    offsetView.close();
    byteView.close();
  }
}
