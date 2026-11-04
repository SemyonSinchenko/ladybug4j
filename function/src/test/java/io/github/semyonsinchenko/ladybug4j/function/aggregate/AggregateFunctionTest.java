package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The aggregate state kernels of change 43 task 2.2 over hand-checked rows. */
class AggregateFunctionTest {

  private static final int CAPACITY = 64;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;
  private final List<ValueVector> vectors = new ArrayList<>();

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("aggregate", ScopeRole.WORKER);
    state = DataChunkState.create(CAPACITY, governor, scope);
  }

  @AfterEach
  void tearDown() {
    for (ValueVector vector : vectors) {
      vector.close();
    }
    state.close();
    scope.close();
  }

  /** A state area of {@code rows} entries of one aggregate, with its own heap byte store. */
  private static final class Area {
    final AggregateFunction function;
    final MemorySegment region;
    final HeapStore store = new HeapStore();
    final long rows;
    final AggregateEntries entries;

    Area(AggregateKind kind, PhysicalTypeId argument, int rows) {
      this.function = new AggregateFunction(kind, argument, 0);
      this.rows = rows;
      // Eight bytes ahead of the state, so the base offset is exercised.
      this.region = MemorySegment.ofArray(new byte[8 + rows * function.stateBytes()]);
      this.entries = new AggregateEntries(CAPACITY);
    }

    /** Points batch entry {@code index} at row {@code row}. */
    Area at(int index, long row) {
      entries.set(index, region, 8, rows, row, store);
      return this;
    }
  }

  /** A store of heap buffers of at most 32 bytes, so long values span several buffers. */
  private static final class HeapStore implements ByteStore {
    final List<MemorySegment> buffers = new ArrayList<>();
    long used = 32;
    long garbage;

    @Override
    public MemorySegment buffer(int index) {
      return buffers.get(index);
    }

    @Override
    public long append(MemorySegment source, long offset, int length) {
      if (buffers.isEmpty() || used + length > buffers.getLast().byteSize()) {
        buffers.add(MemorySegment.ofArray(new byte[Math.max(32, length)]));
        used = 0;
      }
      MemorySegment.copy(source, offset, buffers.getLast(), used, length);
      long location = ((long) (buffers.size() - 1) << 32) | used;
      used += length;
      return location;
    }

    @Override
    public void addGarbage(long bytes) {
      garbage += bytes;
    }
  }

  private ValueVector int64(Long... values) {
    return keep(TestVectors.int64(state, governor, scope, values));
  }

  private ValueVector keep(ValueVector vector) {
    vectors.add(vector);
    return vector;
  }

  private static int[] range(int count) {
    int[] positions = new int[count];
    for (int i = 0; i < count; i++) {
      positions[i] = i;
    }
    return positions;
  }

  /** Writes entry {@code index}'s result into a fresh one-row view and returns it as an object. */
  private Object result(Area area, int index, VectorLayout layout) {
    boolean minOrMax =
        area.function.kind() == AggregateKind.MIN || area.function.kind() == AggregateKind.MAX;
    if (minOrMax && area.function.argument() == PhysicalTypeId.STRING) {
      if (area.function.isNull(area.entries, index)) {
        return null;
      }
      byte[] bytes = new byte[area.function.stringLength(area.entries, index)];
      area.function.copyString(area.entries, index, MemorySegment.ofArray(bytes), 0);
      return new String(bytes, StandardCharsets.UTF_8);
    }
    ValueVector out = keep(ValueVector.allocate(layout, CAPACITY, state, governor, scope));
    out.setBaseAndCount(0, 1);
    VectorView view = out.openWriteView(0, 1);
    area.function.write(area.entries, index, view, 0, new X87());
    if (!view.isValid(0)) {
      return null;
    }
    return switch (layout.form()) {
      case BOOLEAN -> view.getBoolean(0);
      case FIXED_WIDTH ->
          switch (layout.byteWidth()) {
            case 16 ->
                BigInteger.valueOf(view.int128High(0))
                    .shiftLeft(64)
                    .add(new BigInteger(Long.toUnsignedString(view.int128Low(0))));
            case 8 ->
                area.function.kind() == AggregateKind.AVG
                    ? (Object) view.getDouble(0)
                    : (Object) view.getLong(0);
            case 4 -> view.getInt(0);
            default -> throw new AssertionError(layout);
          };
      default -> throw new AssertionError(layout);
    };
  }

  private static final VectorLayout INT64 = VectorLayout.fixedWidth(8, true);
  private static final VectorLayout INT128 = VectorLayout.fixedWidth(16, true);

  @Test
  void countsSumsAndAveragesSkipNullsAndWeighMultiplicity() {
    ValueVector values = int64(5L, null, 7L, null, -2L);
    int[] positions = range(5);
    for (AggregateKind kind :
        List.of(
            AggregateKind.COUNT_STAR, AggregateKind.COUNT, AggregateKind.SUM, AggregateKind.AVG)) {
      PhysicalTypeId argument = kind == AggregateKind.COUNT_STAR ? null : PhysicalTypeId.INT64;
      // updateEach: rows 0-4 go to entries 0,1,0,1,0 of a two-entry area.
      Area each = new Area(kind, argument, 2);
      for (int i = 0; i < 5; i++) {
        each.at(i, i % 2);
      }
      each.function.updateEach(
          each.entries, 5, argument == null ? null : values.view(), positions, 3);
      // updateAll: every row into entry 0.
      Area all = new Area(kind, argument, 1).at(0, 0);
      all.function.updateAll(
          all.entries,
          0,
          argument == null ? null : values,
          SelectionVector.all(0, 5),
          positions,
          5,
          3);
      switch (kind) {
        case COUNT_STAR -> {
          assertEquals(9L, result(each, 0, INT64));
          assertEquals(6L, result(each, 1, INT64));
          assertEquals(15L, result(all, 0, INT64));
        }
        case COUNT -> {
          assertEquals(9L, result(each, 0, INT64));
          assertEquals(0L, result(each, 1, INT64), "an all-null entry counts 0");
          assertEquals(9L, result(all, 0, INT64));
        }
        case SUM -> {
          assertEquals(BigInteger.valueOf(30), result(each, 0, INT128));
          assertEquals(null, result(each, 1, INT128), "an all-null entry sums to null");
          assertEquals(BigInteger.valueOf(30), result(all, 0, INT128));
        }
        case AVG -> {
          assertEquals(10.0 / 3, result(each, 0, INT64));
          assertEquals(null, result(each, 1, INT64));
          assertEquals(10.0 / 3, result(all, 0, INT64));
        }
        default -> throw new AssertionError(kind);
      }
    }
  }

  @Test
  void combineMergesPartialStates() {
    ValueVector values = int64(4L, 6L, null);
    for (AggregateKind kind :
        List.of(AggregateKind.COUNT, AggregateKind.SUM, AggregateKind.AVG, AggregateKind.MIN)) {
      Area area = new Area(kind, PhysicalTypeId.INT64, 3);
      area.at(0, 0).at(1, 1).at(2, 2);
      area.function.updateEach(area.entries, 3, values.view(), range(3), 2);
      // 0 <- 1 (both seen), 2 (null) <- 0, 0 <- 2 (the all-null entry changes nothing).
      area.function.combine(area.entries, 0, area.entries, 1);
      Area target = new Area(kind, PhysicalTypeId.INT64, 1).at(0, 0);
      target.function.combine(target.entries, 0, area.entries, 0);
      target.function.combine(target.entries, 0, area.entries, 2);
      Object combined = result(target, 0, kind == AggregateKind.SUM ? INT128 : INT64);
      switch (kind) {
        case COUNT -> assertEquals(4L, combined);
        case SUM -> assertEquals(BigInteger.valueOf(20), combined);
        case AVG -> assertEquals(5.0, combined);
        case MIN -> assertEquals(4L, combined);
        default -> throw new AssertionError(kind);
      }
    }
  }

  @Test
  void minAndMaxOrderBoolInt64DateAndIgnoreMultiplicity() {
    ValueVector bools = keep(TestVectors.bools(state, governor, scope, true, null, false, true));
    ValueVector int64s = int64(3L, Long.MIN_VALUE, null, Long.MAX_VALUE, -1L);
    ValueVector dates = keep(TestVectors.int32(state, governor, scope, 19000, null, -5, 20000));
    VectorLayout bool = VectorLayout.booleanLayout(true);
    VectorLayout int32 = VectorLayout.fixedWidth(4, true);
    Object[][] expected = {
      {PhysicalTypeId.BOOL, bools, 4, bool, false, true},
      {PhysicalTypeId.INT64, int64s, 5, INT64, Long.MIN_VALUE, Long.MAX_VALUE},
      {PhysicalTypeId.INT32, dates, 4, int32, -5, 20000},
    };
    for (Object[] row : expected) {
      PhysicalTypeId type = (PhysicalTypeId) row[0];
      ValueVector vector = (ValueVector) row[1];
      int count = (int) row[2];
      for (AggregateKind kind : List.of(AggregateKind.MIN, AggregateKind.MAX)) {
        Area area = new Area(kind, type, 1).at(0, 0);
        area.function.updateAll(
            area.entries, 0, vector, SelectionVector.all(0, count), range(count), count, 7);
        assertEquals(
            kind == AggregateKind.MIN ? row[4] : row[5],
            result(area, 0, (VectorLayout) row[3]),
            kind + " " + type);
      }
    }
  }

  @Test
  void stringMinAndMaxCompareUnsignedBytesWithInlineAndOutOfLineViews() {
    String[] values = {
      "b", "ab", "a", "é", "", "a string well past twelve bytes", "a string well past twelve!"
    };
    ValueVector strings = keep(TestVectors.strings(state, governor, scope, values));
    Area min = new Area(AggregateKind.MIN, PhysicalTypeId.STRING, 1).at(0, 0);
    Area max = new Area(AggregateKind.MAX, PhysicalTypeId.STRING, 1).at(0, 0);
    min.function.updateAll(min.entries, 0, strings, SelectionVector.all(0, 5), range(5), 5, 1);
    max.function.updateAll(max.entries, 0, strings, SelectionVector.all(0, 5), range(5), 5, 1);
    assertEquals("", result(min, 0, null));
    assertEquals("é", result(max, 0, null));
    // Out-of-line values: the second improves on the first, which becomes garbage.
    Area longMax = new Area(AggregateKind.MAX, PhysicalTypeId.STRING, 1).at(0, 0);
    longMax.function.updateEach(longMax.entries, 1, strings.view(), new int[] {5}, 1);
    longMax.function.updateEach(longMax.entries, 1, strings.view(), new int[] {6}, 1);
    assertEquals("a string well past twelve!", result(longMax, 0, null));
    assertEquals("a string well past twelve bytes".length(), longMax.store.garbage);
    // A prefix is smaller; combining copies the winner into the target's store.
    Area longMin = new Area(AggregateKind.MIN, PhysicalTypeId.STRING, 1).at(0, 0);
    longMin.function.combine(longMin.entries, 0, longMax.entries, 0);
    assertEquals("a string well past twelve!", result(longMin, 0, null));
    assertEquals(1, longMin.store.buffers.size());
    longMin.function.updateEach(longMin.entries, 1, strings.view(), new int[] {2}, 1);
    assertEquals("a", result(longMin, 0, null));
    Area empty = new Area(AggregateKind.MAX, PhysicalTypeId.STRING, 1).at(0, 0);
    assertEquals(null, result(empty, 0, null));
  }

  @Test
  void sumGoesBeyondInt64AndOverflowFailsWithTheNativeMessage() {
    Long[] twoPow62 = new Long[8];
    Arrays.fill(twoPow62, 1L << 62);
    ValueVector values = int64(twoPow62);
    Area sum = new Area(AggregateKind.SUM, PhysicalTypeId.INT64, 1).at(0, 0);
    sum.function.updateAll(sum.entries, 0, values, SelectionVector.all(0, 8), range(8), 8, 1);
    assertEquals(BigInteger.ONE.shiftLeft(65), result(sum, 0, INT128));
    // INT64_MAX times 2^63 - 1 is (2^63 - 1)^2, about 2^126; twice that is still in range, and a
    // third time leaves the INT128 range.
    ValueVector max = int64(Long.MAX_VALUE);
    Area overflow = new Area(AggregateKind.SUM, PhysicalTypeId.INT64, 1).at(0, 0);
    for (int i = 0; i < 2; i++) {
      overflow.function.updateEach(overflow.entries, 1, max.view(), new int[] {0}, Long.MAX_VALUE);
    }
    assertEquals(
        BigInteger.valueOf(Long.MAX_VALUE).pow(2).shiftLeft(1), result(overflow, 0, INT128));
    AggregateOverflowException failure =
        assertThrows(
            AggregateOverflowException.class,
            () ->
                overflow.function.updateEach(
                    overflow.entries, 1, max.view(), new int[] {0}, Long.MAX_VALUE));
    assertEquals("Overflow exception: INT128 is out of range: cannot add.", failure.getMessage());
    // The batch-sum path and the negative direction overflow the same way.
    ValueVector min = int64(Long.MIN_VALUE, Long.MIN_VALUE);
    Area negative = new Area(AggregateKind.SUM, PhysicalTypeId.INT64, 1).at(0, 0);
    negative.function.updateAll(
        negative.entries, 0, min, SelectionVector.all(0, 2), range(2), 2, Long.MAX_VALUE);
    assertThrows(
        AggregateOverflowException.class,
        () ->
            negative.function.updateAll(
                negative.entries, 0, min, SelectionVector.all(0, 2), range(2), 2, 1L << 62));
    Area count = new Area(AggregateKind.COUNT_STAR, null, 1).at(0, 0);
    count.function.updateEach(count.entries, 1, null, null, Long.MAX_VALUE);
    assertThrows(
        AggregateOverflowException.class,
        () -> count.function.updateEach(count.entries, 1, null, null, 1));
  }

  @Test
  void stateBytesAndColumnsFollowTheDesignTable() {
    assertEquals(8, AggregateFunction.stateBytes(AggregateKind.COUNT_STAR, null));
    assertEquals(8, AggregateFunction.stateBytes(AggregateKind.COUNT, PhysicalTypeId.STRING));
    assertEquals(17, AggregateFunction.stateBytes(AggregateKind.SUM, PhysicalTypeId.INT64));
    assertEquals(24, AggregateFunction.stateBytes(AggregateKind.AVG, PhysicalTypeId.INT64));
    assertEquals(2, AggregateFunction.stateBytes(AggregateKind.MIN, PhysicalTypeId.BOOL));
    assertEquals(9, AggregateFunction.stateBytes(AggregateKind.MAX, PhysicalTypeId.INT64));
    assertEquals(5, AggregateFunction.stateBytes(AggregateKind.MIN, PhysicalTypeId.INT32));
    assertEquals(17, AggregateFunction.stateBytes(AggregateKind.MAX, PhysicalTypeId.STRING));
    AggregateFunction avg = new AggregateFunction(AggregateKind.AVG, PhysicalTypeId.INT64, 10);
    assertEquals(2560, avg.columnStart(256, 0));
    assertEquals(256 * 26, avg.columnStart(256, 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AggregateFunction(AggregateKind.SUM, PhysicalTypeId.INT32, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AggregateFunction(AggregateKind.MIN, PhysicalTypeId.INTERNAL_ID, 0));
    assertFalse(AggregateKind.COUNT.nullable());
    assertTrue(AggregateKind.MIN.nullable());
  }

  /** No object per row: the per-batch allocation does not grow with the batch size. */
  @Test
  void updatesAllocateNothingPerRow() {
    Long[] many = new Long[CAPACITY];
    String[] strings = new String[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      many[i] = i % 7 == 0 ? null : (long) (i * 31 % 17);
      strings[i] = "value-" + (i * 31 % 17) + "-padding";
    }
    ValueVector values = int64(many);
    ValueVector text = keep(TestVectors.strings(state, governor, scope, strings));
    int[] positions = range(CAPACITY);
    List<Area> areas = new ArrayList<>();
    for (AggregateKind kind : AggregateKind.values()) {
      PhysicalTypeId argument = kind == AggregateKind.COUNT_STAR ? null : PhysicalTypeId.INT64;
      Area area = new Area(kind, argument, CAPACITY);
      for (int i = 0; i < CAPACITY; i++) {
        area.at(i, i % 4);
      }
      areas.add(area);
    }
    Area stringMin = new Area(AggregateKind.MIN, PhysicalTypeId.STRING, CAPACITY);
    for (int i = 0; i < CAPACITY; i++) {
      stringMin.at(i, i % 4);
    }
    long[] measured = new long[2];
    int[] counts = {4, CAPACITY};
    for (int c = 0; c < 2; c++) {
      int count = counts[c];
      SelectionVector selection = SelectionVector.all(0, count);
      measured[c] =
          AllocationBudget.bytesPerIteration(
              () -> {
                for (Area area : areas) {
                  ValueVector argument =
                      area.function.kind() == AggregateKind.COUNT_STAR ? null : values;
                  area.function.updateEach(
                      area.entries, count, argument == null ? null : argument.view(), positions, 1);
                  area.function.updateAll(
                      area.entries, 0, argument, selection, positions, count, 1);
                }
                stringMin.function.updateEach(stringMin.entries, count, text.view(), positions, 1);
              });
    }
    // Per-row allocation would make the long batches allocate more; JIT noise can make the short
    // ones allocate more, which is no row dependence.
    assertTrue(
        measured[1] - measured[0] <= 64,
        "aggregate updates allocate per row: "
            + measured[0]
            + " bytes for 4 rows, "
            + measured[1]
            + " for "
            + CAPACITY);
  }

  @Test
  void minAndMaxAgreeWithTheComparisonDefinitionsForEveryValueType() {
    SplittableRandom random = new SplittableRandom(11);
    int[] all = range(64);

    ValueVector bools = keep(TestVectors.bools(state, governor, scope, randomBools(random, 64)));
    assertMinMax(bools, all, PhysicalTypeId.BOOL, VectorLayout.booleanLayout(true));

    Long[] longs = new Long[64];
    for (int i = 0; i < longs.length; i++) {
      longs[i] =
          i == 0
              ? Long.valueOf(Long.MAX_VALUE)
              : i == 1
                  ? Long.valueOf(Long.MIN_VALUE)
                  : i % 9 == 4 ? null : Long.valueOf(random.nextLong());
    }
    assertMinMax(int64(longs), all, PhysicalTypeId.INT64, INT64);

    Integer[] dates = new Integer[64];
    for (int i = 0; i < dates.length; i++) {
      dates[i] =
          i == 0
              ? Integer.valueOf(Integer.MAX_VALUE)
              : i == 1
                  ? Integer.valueOf(Integer.MIN_VALUE)
                  : i % 7 == 3 ? null : Integer.valueOf(random.nextInt());
    }
    assertMinMax(
        keep(TestVectors.int32(state, governor, scope, dates)),
        all,
        PhysicalTypeId.INT32,
        VectorLayout.fixedWidth(4, true));

    String[] strings = new String[64];
    for (int i = 0; i < strings.length; i++) {
      strings[i] =
          i == 0
              ? ""
              : i == 1
                  ? "abcdefghijklmnop" // longer than the 12-byte prefix
                  : i == 2
                      ? "abcdefghijkl" // exactly the prefix
                      : i == 3
                          ? "abcdefghijklZ" // shares the prefix
                          : i == 4 ? null : randomString(random);
    }
    assertMinMax(
        keep(TestVectors.strings(state, governor, scope, strings)),
        all,
        PhysicalTypeId.STRING,
        VectorLayout.utf8(true));
  }

  private void assertMinMax(
      ValueVector values, int[] positions, PhysicalTypeId type, VectorLayout layout) {
    Object expectedMin = expected(values, type, true);
    Object expectedMax = expected(values, type, false);
    assertEquals(
        expectedMin, runMinMax(AggregateKind.MIN, type, values, positions, layout), type + " MIN");
    assertEquals(
        expectedMax, runMinMax(AggregateKind.MAX, type, values, positions, layout), type + " MAX");
  }

  private Object runMinMax(
      AggregateKind kind,
      PhysicalTypeId type,
      ValueVector values,
      int[] positions,
      VectorLayout layout) {
    Area area = new Area(kind, type, 4).at(0, 0);
    int[] one = new int[1];
    for (int position : positions) {
      one[0] = position;
      area.function.updateEach(area.entries, 1, values.view(), one, 1);
    }
    return result(area, 0, layout);
  }

  private static Object expected(ValueVector values, PhysicalTypeId type, boolean minimum) {
    VectorView view = values.view();
    Object best = null;
    for (int row = 0; row < view.count(); row++) {
      if (!view.isValid(row)) {
        continue;
      }
      boolean replace;
      Object candidate;
      if (type == PhysicalTypeId.STRING) {
        String text = utf8(view, row);
        candidate = text;
        replace =
            best == null
                || (minimum
                    ? compareStrings(view, row, (String) best) < 0
                    : compareStrings(view, row, (String) best) > 0);
      } else {
        candidate =
            switch (type) {
              case BOOL -> view.getBoolean(row);
              case INT64 -> view.getLong(row);
              case INT32 -> view.getInt(row);
              default -> throw new AssertionError(type);
            };
        replace =
            best == null
                || switch (type) {
                  case BOOL ->
                      minimum
                          ? ComparisonDefinitions.lessThanBool((Boolean) candidate, (Boolean) best)
                          : ComparisonDefinitions.greaterThanBool(
                              (Boolean) candidate, (Boolean) best);
                  case INT64 ->
                      minimum
                          ? ComparisonDefinitions.lessThanInt64((Long) candidate, (Long) best)
                          : ComparisonDefinitions.greaterThanInt64((Long) candidate, (Long) best);
                  case INT32 ->
                      minimum
                          ? ComparisonDefinitions.lessThanInt32((Integer) candidate, (Integer) best)
                          : ComparisonDefinitions.greaterThanInt32(
                              (Integer) candidate, (Integer) best);
                  default -> throw new AssertionError(type);
                };
      }
      if (replace) {
        best = candidate;
      }
    }
    return best;
  }

  private static int compareStrings(VectorView view, int row, String stored) {
    byte[] storedBytes = stored.getBytes(StandardCharsets.UTF_8);
    return ScalarFunctions.compareBytes(
        view.data(),
        view.utf8Start(row),
        (int) (view.utf8End(row) - view.utf8Start(row)),
        MemorySegment.ofArray(storedBytes),
        0,
        storedBytes.length);
  }

  private static String utf8(VectorView view, int row) {
    long start = view.utf8Start(row);
    long length = view.utf8End(row) - start;
    return new String(
        view.data().asSlice(start, length).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
        StandardCharsets.UTF_8);
  }

  private static Boolean[] randomBools(SplittableRandom random, int count) {
    Boolean[] out = new Boolean[count];
    for (int i = 0; i < count; i++) {
      out[i] = i % 9 == 4 ? null : random.nextInt(3) != 0;
    }
    return out;
  }

  private static String randomString(SplittableRandom random) {
    int length = random.nextInt(0, 20);
    StringBuilder text = new StringBuilder();
    for (int i = 0; i < length; i++) {
      text.append((char) ('a' + random.nextInt(4)));
    }
    return text.toString();
  }
}
