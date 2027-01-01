package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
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
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import io.github.semyonsinchenko.ladybug4j.function.spi.AggregateDefinition;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The aggregate state kernels over hand-checked rows. */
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
  /** A plugin aggregate over INT64: a wrapping sum, so its updates only add. */
  private static final FunctionOverload PLUGIN_SUM = pluginSum();

  private static FunctionOverload pluginSum() {
    try {
      MethodHandles.Lookup lookup = MethodHandles.lookup();
      MethodType unary = MethodType.methodType(long.class, long.class);
      MethodType binary = MethodType.methodType(long.class, long.class, long.class);
      return FunctionOverload.pluginAggregate(
          "PLUGIN_SUM",
          LogicalTypeId.INT64,
          LogicalTypeId.INT64,
          false,
          new AggregateDefinition(
              LogicalTypeId.INT64,
              MethodHandles.constant(long.class, 0L),
              lookup.findStatic(Long.class, "sum", binary),
              lookup.findStatic(Long.class, "sum", binary),
              MethodHandles.identity(long.class).asType(unary)));
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static final class Area {
    final AggregateFunction function;
    final MemorySegment region;
    final HeapStore store = new HeapStore();
    final long rows;
    final AggregateEntries entries;

    Area(AggregateKind kind, PhysicalTypeId argument, int rows) {
      this(
          kind == AggregateKind.PLUGIN
              ? AggregateFunction.of(PLUGIN_SUM, argument, 0)
              : new AggregateFunction(kind, argument, 0),
          rows);
    }

    Area(AggregateFunction function, int rows) {
      this.function = function;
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
      long location = allocate(length);
      MemorySegment.copy(source, offset, buffers.getLast(), location & 0xFFFFFFFFL, length);
      return location;
    }

    @Override
    public long allocate(int length) {
      if (buffers.isEmpty() || used + length > buffers.getLast().byteSize()) {
        buffers.add(MemorySegment.ofArray(new byte[Math.max(32, length)]));
        used = 0;
      }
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
    area.function.write(area.entries, index, view, 0);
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
            case 2 -> view.getShort(0);
            case 1 -> view.getByte(0);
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
    assertEquals(17, AggregateFunction.stateBytes(AggregateKind.SUM, PhysicalTypeId.INT8));
    assertEquals(24, AggregateFunction.stateBytes(AggregateKind.AVG, PhysicalTypeId.UINT64));
    assertEquals(2, AggregateFunction.stateBytes(AggregateKind.MIN, PhysicalTypeId.UINT8));
    assertEquals(3, AggregateFunction.stateBytes(AggregateKind.MAX, PhysicalTypeId.INT16));
    assertEquals(5, AggregateFunction.stateBytes(AggregateKind.MAX, PhysicalTypeId.UINT32));
    assertEquals(9, AggregateFunction.stateBytes(AggregateKind.MIN, PhysicalTypeId.UINT64));
    // An unsigned SUM returns UINT128, and the 128-bit types aggregate.
    assertEquals(17, AggregateFunction.stateBytes(AggregateKind.SUM, PhysicalTypeId.UINT32));
    assertEquals(17, AggregateFunction.stateBytes(AggregateKind.MIN, PhysicalTypeId.INT128));
    assertEquals(24, AggregateFunction.stateBytes(AggregateKind.AVG, PhysicalTypeId.UINT128));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AggregateFunction(AggregateKind.SUM, PhysicalTypeId.BOOL, 0));
    // The floating types aggregate; DOUBLE MIN keeps its eight bytes, FLOAT four.
    assertEquals(9, AggregateFunction.stateBytes(AggregateKind.MIN, PhysicalTypeId.DOUBLE));
    assertEquals(5, AggregateFunction.stateBytes(AggregateKind.MAX, PhysicalTypeId.FLOAT));
    assertEquals(24, AggregateFunction.stateBytes(AggregateKind.AVG, PhysicalTypeId.FLOAT));
    assertThrows(
        IllegalArgumentException.class,
        () -> new AggregateFunction(AggregateKind.MIN, PhysicalTypeId.INTERNAL_ID, 0));
    assertFalse(AggregateKind.COUNT.nullable());
    assertTrue(AggregateKind.MIN.nullable());
  }

  /**
   * Decimal {@code SUM} and {@code AVG} results over the unscaled values: the sum as is, the
   * average scaled by {@code 10^extra} and rounded half away from zero, against {@link BigDecimal}.
   */
  @Test
  void decimalSumsAndAveragesMatchBigDecimal() {
    SplittableRandom random = new SplittableRandom(365);
    int groups = 7;
    Long[] values = new Long[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      values[i] =
          i % 11 == 5
              ? null
              : random.nextLong(-999_999_999_999_999_999L, 1_000_000_000_000_000_000L);
    }
    // Small values too, so the rounding digit is often exactly half.
    Long[] small = new Long[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      small[i] = (long) random.nextInt(-3, 4);
    }
    for (Long[] data : List.<Long[]>of(values, small)) {
      ValueVector vector = int64(data);
      for (int extra = 0; extra <= 6; extra++) {
        AggregateFunction average =
            new AggregateFunction(AggregateKind.AVG, PhysicalTypeId.INT64, 0)
                .decimalResult(2, 2 + extra);
        Area area = new Area(average, groups);
        for (int i = 0; i < CAPACITY; i++) {
          area.at(i, i % groups);
        }
        area.function.updateEach(area.entries, CAPACITY, vector.view(), range(CAPACITY), 1);
        for (int g = 0; g < groups; g++) {
          BigInteger sum = BigInteger.ZERO;
          long count = 0;
          for (int i = g; i < CAPACITY; i += groups) {
            if (data[i] != null) {
              sum = sum.add(BigInteger.valueOf(data[i]));
              count++;
            }
          }
          BigInteger expected =
              new BigDecimal(sum)
                  .divide(BigDecimal.valueOf(count), extra, java.math.RoundingMode.HALF_UP)
                  .unscaledValue();
          assertEquals(expected, result(area, g, INT128), "AVG extra " + extra + " group " + g);
        }
      }
      AggregateFunction sum =
          new AggregateFunction(AggregateKind.SUM, PhysicalTypeId.INT64, 0).decimalResult(3, 3);
      Area area = new Area(sum, 1).at(0, 0);
      area.function.updateAll(
          area.entries, 0, vector, SelectionVector.all(0, CAPACITY), range(CAPACITY), CAPACITY, 1);
      BigInteger expected = BigInteger.ZERO;
      for (Long value : data) {
        expected = value == null ? expected : expected.add(BigInteger.valueOf(value));
      }
      assertEquals(expected, result(area, 0, INT128));
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new AggregateFunction(AggregateKind.AVG, PhysicalTypeId.INT64, 0).decimalResult(2, 9));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new AggregateFunction(AggregateKind.SUM, PhysicalTypeId.INT64, 0).decimalResult(2, 3));
    assertThrows(
        IllegalStateException.class,
        () ->
            new AggregateFunction(AggregateKind.MIN, PhysicalTypeId.INT64, 0).decimalResult(2, 2));
  }

  /** A decimal sum whose magnitude reaches {@code 10^38} fails naming the result type. */
  @Test
  void aDecimalSumFailsAtTenToThe38() {
    BigInteger sixE37 = BigInteger.TEN.pow(37).multiply(BigInteger.valueOf(6));
    ValueVector wide =
        keep(
            ValueVector.allocate(
                VectorLayout.fixedWidth(16, true), CAPACITY, state, governor, scope));
    for (int i = 0; i < 3; i++) {
      BigInteger value = i < 2 ? sixE37 : sixE37.negate();
      wide.setInt128(i, value.longValue(), value.shiftRight(64).longValue());
    }
    wide.setBaseAndCount(0, 3);
    AggregateFunction sum =
        new AggregateFunction(AggregateKind.SUM, PhysicalTypeId.INT128, 0).decimalResult(0, 0);
    Area two = new Area(sum, 1).at(0, 0).at(1, 0);
    two.function.updateEach(two.entries, 2, wide.view(), range(2), 1);
    AggregateOverflowException failure =
        assertThrows(AggregateOverflowException.class, () -> result(two, 0, INT128));
    assertEquals(
        "Overflow exception: DECIMAL(38, 0) is out of range: cannot add.", failure.getMessage());
    Area three = new Area(sum, 1).at(0, 0).at(1, 0).at(2, 0);
    three.function.updateEach(three.entries, 3, wide.view(), range(3), 1);
    assertEquals(sixE37, result(three, 0, INT128));
  }

  /** Writing decimal sums and averages allocates nothing per result row. */
  @Tag("allocation")
  @Test
  void decimalResultsAllocateNothingPerRow() {
    Long[] data = new Long[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      data[i] = i % 9 == 0 ? null : (long) (i * 7919 % 2003 - 1000);
    }
    ValueVector vector = int64(data);
    List<Area> areas =
        List.of(
            new Area(
                new AggregateFunction(AggregateKind.SUM, PhysicalTypeId.INT64, 0)
                    .decimalResult(2, 2),
                CAPACITY),
            new Area(
                new AggregateFunction(AggregateKind.AVG, PhysicalTypeId.INT64, 0)
                    .decimalResult(2, 6),
                CAPACITY));
    for (Area area : areas) {
      for (int i = 0; i < CAPACITY; i++) {
        area.at(i, i % 16);
      }
      area.function.updateEach(area.entries, CAPACITY, vector.view(), range(CAPACITY), 1);
    }
    ValueVector out =
        keep(
            ValueVector.allocate(
                VectorLayout.fixedWidth(16, true), CAPACITY, state, governor, scope));
    out.setBaseAndCount(0, CAPACITY);
    VectorView view = out.openWriteView(0, CAPACITY);
    long[] measured = new long[2];
    int[] counts = {4, CAPACITY};
    for (int c = 0; c < 2; c++) {
      int count = counts[c];
      measured[c] =
          AllocationBudget.bytesPerIteration(
              () -> {
                for (Area area : areas) {
                  for (int row = 0; row < count; row++) {
                    area.function.write(area.entries, row, view, row);
                  }
                }
              });
    }
    assertTrue(
        measured[1] - measured[0] <= 64,
        "decimal results allocate per row: " + measured[0] + " bytes for 4, " + measured[1]);
  }

  /** No object per row: the per-batch allocation does not grow with the batch size. */
  @Tag("allocation")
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
      if (kind == AggregateKind.COLLECT) {
        // Its state grows with every value; CollectListsTest measures it over off-heap stores.
        continue;
      }
      PhysicalTypeId argument = kind == AggregateKind.COUNT_STAR ? null : PhysicalTypeId.INT64;
      Area area = new Area(kind, argument, CAPACITY);
      for (int i = 0; i < CAPACITY; i++) {
        area.at(i, i % 4);
      }
      areas.add(area);
    }
    Long[] bytes = new Long[CAPACITY];
    Long[] unsigned = new Long[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      bytes[i] = i % 5 == 0 ? null : (long) (i * 37 % 256 - 128);
      unsigned[i] = i % 6 == 0 ? null : -1L - i * 977L;
    }
    ValueVector int8s = keep(TestVectors.integers(state, governor, scope, 1, bytes));
    ValueVector uint64s = keep(TestVectors.integers(state, governor, scope, 8, unsigned));
    Long[] doubleBits = new Long[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      doubleBits[i] = i % 7 == 0 ? null : Double.doubleToRawLongBits(i * 0.25 - 3);
    }
    ValueVector doubles = keep(TestVectors.integers(state, governor, scope, 8, doubleBits));
    // 128-bit inputs, small enough that no measured iteration overflows a sum, with
    // the high word in use for the negative INT128 values.
    ValueVector int128s =
        keep(
            ValueVector.allocate(
                VectorLayout.fixedWidth(16, true), CAPACITY, state, governor, scope));
    ValueVector uint128s =
        keep(
            ValueVector.allocate(
                VectorLayout.fixedWidth(16, true), CAPACITY, state, governor, scope));
    for (int i = 0; i < CAPACITY; i++) {
      if (i % 8 == 0) {
        int128s.setNull(i);
        uint128s.setNull(i);
      } else {
        int128s.setInt128(i, i - 32L, (i - 32L) >> 63);
        uint128s.setInt128(i, i * 1000L, 0L);
      }
    }
    int128s.setBaseAndCount(0, CAPACITY);
    uint128s.setBaseAndCount(0, CAPACITY);
    List<Area> widthAreas = new ArrayList<>();
    List<ValueVector> widthArguments = new ArrayList<>();
    for (AggregateKind kind :
        List.of(AggregateKind.SUM, AggregateKind.AVG, AggregateKind.MIN, AggregateKind.MAX)) {
      widthAreas.add(new Area(kind, PhysicalTypeId.INT8, CAPACITY));
      widthArguments.add(int8s);
      // An unsigned SUM returns UINT128.
      widthAreas.add(new Area(kind, PhysicalTypeId.UINT64, CAPACITY));
      widthArguments.add(uint64s);
      widthAreas.add(new Area(kind, PhysicalTypeId.INT128, CAPACITY));
      widthArguments.add(int128s);
      widthAreas.add(new Area(kind, PhysicalTypeId.UINT128, CAPACITY));
      widthArguments.add(uint128s);
      // The floating state of every kind over a DOUBLE input.
      widthAreas.add(new Area(kind, PhysicalTypeId.DOUBLE, CAPACITY));
      widthArguments.add(doubles);
    }
    for (Area area : widthAreas) {
      for (int i = 0; i < CAPACITY; i++) {
        area.at(i, i % 4);
      }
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
                for (int a = 0; a < widthAreas.size(); a++) {
                  Area area = widthAreas.get(a);
                  ValueVector argument = widthArguments.get(a);
                  area.function.updateEach(area.entries, count, argument.view(), positions, 1);
                  area.function.updateAll(
                      area.entries, 0, argument, selection, positions, count, 1);
                }
                stringMin.function.updateEach(stringMin.entries, count, text.view(), positions, 1);
                stringMin.function.updateAll(
                    stringMin.entries, 0, text, selection, positions, count, 1);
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

  /**
   * {@code updateAll} keeps the entry's state in locals for a whole batch. Over several batches
   * into one entry, it must leave exactly the state that offering the same rows one by one leaves:
   * NaN and signed zeros, nulls, ties, inline and out-of-line strings, sparse positions, and
   * floating sums with a multiplicity above one.
   */
  @Test
  void batchUpdatesLeaveTheStateOfRowByRowOffers() {
    SplittableRandom random = new SplittableRandom(1311);
    int rows = 64;
    double[] specials = {Double.NaN, 0.0, -0.0, 1.5, -1.5, Double.POSITIVE_INFINITY};
    Long[] doubleBits = new Long[rows];
    Long[] plainDoubleBits = new Long[rows];
    Long[] floatBits = new Long[rows];
    Long[] int32s = new Long[rows];
    Long[] uint8s = new Long[rows];
    String[] strings = new String[rows];
    for (int i = 0; i < rows; i++) {
      boolean isNull = i % 7 == 3;
      double value =
          random.nextInt(3) == 0
              ? specials[random.nextInt(specials.length)]
              : random.nextInt(-20, 20) / 4.0;
      doubleBits[i] = isNull ? null : Double.doubleToRawLongBits(value);
      // Without NaN, after which the MIN/MAX state no longer depends on the state before it.
      plainDoubleBits[i] =
          isNull ? null : Double.doubleToRawLongBits(Double.isNaN(value) ? -0.0 : value);
      floatBits[i] = isNull ? null : (long) Float.floatToRawIntBits((float) value);
      int32s[i] = isNull ? null : (long) random.nextInt(-5, 5);
      uint8s[i] = isNull ? null : (long) random.nextInt(256);
      strings[i] =
          isNull
              ? null
              : switch (random.nextInt(8)) {
                case 0 -> "";
                case 1, 2, 3 -> "short" + random.nextInt(100);
                case 4, 5, 6 -> "a much longer string than twelve bytes " + random.nextInt(100);
                default -> "short1";
              };
    }
    List<ValueVector> arguments =
        List.of(
            keep(TestVectors.integers(state, governor, scope, 8, doubleBits)),
            keep(TestVectors.integers(state, governor, scope, 4, floatBits)),
            keep(TestVectors.integers(state, governor, scope, 4, int32s)),
            keep(TestVectors.integers(state, governor, scope, 1, uint8s)),
            keep(TestVectors.strings(state, governor, scope, strings)),
            keep(TestVectors.bools(state, governor, scope, randomBools(random, rows))),
            keep(TestVectors.integers(state, governor, scope, 8, plainDoubleBits)));
    List<PhysicalTypeId> types =
        List.of(
            PhysicalTypeId.DOUBLE,
            PhysicalTypeId.FLOAT,
            PhysicalTypeId.INT32,
            PhysicalTypeId.UINT8,
            PhysicalTypeId.STRING,
            PhysicalTypeId.BOOL,
            PhysicalTypeId.DOUBLE);
    List<VectorLayout> layouts =
        List.of(
            INT64,
            VectorLayout.fixedWidth(4, true),
            VectorLayout.fixedWidth(4, true),
            VectorLayout.fixedWidth(1, true),
            VectorLayout.utf8(true),
            VectorLayout.booleanLayout(true),
            INT64);
    // Sparse, ordered, unique positions in three batches of different sizes.
    int[][] batches = new int[3][];
    int[] sizes = {20, 7, 30};
    for (int b = 0; b < batches.length; b++) {
      batches[b] = random.ints(0, rows).distinct().limit(sizes[b]).sorted().toArray();
    }
    for (int t = 0; t < types.size(); t++) {
      for (AggregateKind kind : List.of(AggregateKind.MIN, AggregateKind.MAX)) {
        assertBatchesMatchRows(kind, types.get(t), arguments.get(t), layouts.get(t), batches, 1);
      }
    }
    for (AggregateKind kind : List.of(AggregateKind.SUM, AggregateKind.AVG)) {
      assertBatchesMatchRows(kind, PhysicalTypeId.DOUBLE, arguments.get(0), INT64, batches, 3);
      assertBatchesMatchRows(kind, PhysicalTypeId.FLOAT, arguments.get(1), INT64, batches, 3);
    }
  }

  /**
   * Grouped {@code MIN}/{@code MAX} batches whose entries spread over three state areas, with
   * repeated groups and every fixed-width type, leave each group the state of offering its rows one
   * by one (the per-area loops). Batches of one size follow each other, so the per-batch grouping
   * by area must be redone when the entries are re-pointed.
   */
  @Test
  void groupedOffersOverSeveralStateAreasLeaveTheStateOfRowByRowOffers() {
    SplittableRandom random = new SplittableRandom(13513);
    int rows = CAPACITY;
    double[] specials = {Double.NaN, 0.0, -0.0, 1.5, -1.5, Double.NEGATIVE_INFINITY};
    record Case(PhysicalTypeId type, int width, VectorLayout layout, Long[] values) {}
    List<Case> cases = new ArrayList<>();
    PhysicalTypeId[][] integers = {
      {PhysicalTypeId.INT8, PhysicalTypeId.UINT8},
      {PhysicalTypeId.INT16, PhysicalTypeId.UINT16},
      {PhysicalTypeId.INT32, PhysicalTypeId.UINT32},
      {PhysicalTypeId.INT64, PhysicalTypeId.UINT64}
    };
    int[] widths = {1, 2, 4, 8};
    for (int w = 0; w < widths.length; w++) {
      Long[] values = new Long[rows];
      for (int i = 0; i < rows; i++) {
        values[i] = i % 9 == 4 ? null : random.nextLong();
      }
      for (PhysicalTypeId type : integers[w]) {
        cases.add(new Case(type, widths[w], VectorLayout.fixedWidth(widths[w], true), values));
      }
    }
    for (boolean nan : new boolean[] {true, false}) {
      Long[] doubles = new Long[rows];
      Long[] floats = new Long[rows];
      for (int i = 0; i < rows; i++) {
        double value =
            random.nextInt(3) == 0
                ? specials[random.nextInt(specials.length)]
                : random.nextInt(-20, 20) / 4.0;
        if (!nan && Double.isNaN(value)) {
          value = -0.0;
        }
        doubles[i] = i % 7 == 3 ? null : Double.doubleToRawLongBits(value);
        floats[i] = i % 7 == 3 ? null : (long) Float.floatToRawIntBits((float) value);
      }
      cases.add(new Case(PhysicalTypeId.DOUBLE, 8, INT64, doubles));
      cases.add(new Case(PhysicalTypeId.FLOAT, 4, VectorLayout.fixedWidth(4, true), floats));
    }
    int areas = 3;
    int groups = 4;
    int tuples = 48;
    int[][] batchAreas = new int[3][tuples];
    int[][] batchGroups = new int[3][tuples];
    int[][] batchPositions = new int[3][tuples];
    for (int b = 0; b < 3; b++) {
      for (int t = 0; t < tuples; t++) {
        batchAreas[b][t] = random.nextInt(areas);
        batchGroups[b][t] = random.nextInt(groups);
        batchPositions[b][t] = random.nextInt(rows);
      }
    }
    for (Case c : cases) {
      ValueVector argument =
          keep(TestVectors.integers(state, governor, scope, c.width(), c.values()));
      for (AggregateKind kind : List.of(AggregateKind.MIN, AggregateKind.MAX)) {
        Area[] batched = new Area[areas];
        Area[] perRow = new Area[areas];
        for (int a = 0; a < areas; a++) {
          batched[a] = new Area(kind, c.type(), groups);
          perRow[a] = new Area(kind, c.type(), groups);
        }
        AggregateFunction function = batched[0].function;
        AggregateEntries entries = new AggregateEntries(CAPACITY);
        int[] one = new int[1];
        // Slot a is area a, defined once: later batches only re-point the entries.
        for (int a = 0; a < areas; a++) {
          entries.defineSlot(a, batched[a].region, 8, groups, batched[a].store);
        }
        for (int b = 0; b < 3; b++) {
          for (int t = 0; t < tuples; t++) {
            entries.point(t, batchAreas[b][t], batchGroups[b][t]);
          }
          function.updateEach(entries, tuples, argument.view(), batchPositions[b], 1);
          for (int t = 0; t < tuples; t++) {
            Area reference = perRow[batchAreas[b][t]].at(0, batchGroups[b][t]);
            one[0] = batchPositions[b][t];
            // The one-entry loop of updateAll, not the per-area loops under test.
            reference.function.updateAll(
                reference.entries, 0, argument, SelectionVector.all(0, rows), one, 1, 1);
          }
          for (int a = 0; a < areas; a++) {
            for (int g = 0; g < groups; g++) {
              assertEquals(
                  result(perRow[a].at(0, g), 0, c.layout()),
                  result(batched[a].at(0, g), 0, c.layout()),
                  kind + " " + c.type() + " batch " + b + " area " + a + " group " + g);
            }
          }
        }
      }
    }
  }

  /**
   * Grouped COUNT, COUNT_STAR, SUM and AVG over every numeric type, and MIN and MAX over BOOL,
   * INT128, UINT128 and STRING, update per state area (or, for strings, through local argument
   * segments) and leave the state of single-row updates, with nulls, a base offset into the
   * argument and multiplicities 1 and 3.
   */
  @Test
  void groupedUpdatesOverSeveralStateAreasLeaveTheStateOfRowByRowUpdates() {
    SplittableRandom random = new SplittableRandom(13518);
    int rows = CAPACITY;
    record Case(AggregateKind kind, PhysicalTypeId type, ValueVector argument, VectorLayout out) {}
    List<Case> cases = new ArrayList<>();
    PhysicalTypeId[][] integers = {
      {PhysicalTypeId.INT8, PhysicalTypeId.UINT8},
      {PhysicalTypeId.INT16, PhysicalTypeId.UINT16},
      {PhysicalTypeId.INT32, PhysicalTypeId.UINT32},
      {PhysicalTypeId.INT64, PhysicalTypeId.UINT64}
    };
    int[] widths = {1, 2, 4, 8};
    for (int w = 0; w < widths.length; w++) {
      Long[] values = new Long[rows];
      for (int i = 0; i < rows; i++) {
        values[i] = i % 9 == 4 ? null : random.nextLong();
      }
      ValueVector argument = keep(TestVectors.integers(state, governor, scope, widths[w], values));
      for (PhysicalTypeId type : integers[w]) {
        cases.add(new Case(AggregateKind.SUM, type, argument, INT128));
        cases.add(new Case(AggregateKind.AVG, type, argument, INT64));
      }
      cases.add(new Case(AggregateKind.COUNT, integers[w][0], argument, INT64));
    }
    Long[] doubles = new Long[rows];
    Long[] floats = new Long[rows];
    Boolean[] bools = new Boolean[rows];
    String[] strings = new String[rows];
    ValueVector wide =
        keep(
            ValueVector.allocate(
                VectorLayout.fixedWidth(16, true), CAPACITY, state, governor, scope));
    for (int i = 0; i < rows; i++) {
      double value = random.nextInt(-20, 20) / 4.0;
      doubles[i] = i % 7 == 3 ? null : Double.doubleToRawLongBits(value);
      floats[i] = i % 7 == 3 ? null : (long) Float.floatToRawIntBits((float) value);
      bools[i] = i % 5 == 2 ? null : random.nextBoolean();
      strings[i] =
          i % 6 == 1
              ? null
              : "s" + random.nextInt(50) + (random.nextBoolean() ? " past twelve" : "");
      if (i % 8 == 5) {
        wide.setNull(i);
      } else {
        wide.setInt128(i, random.nextLong(), random.nextInt(-3, 3));
      }
    }
    wide.setBaseAndCount(0, rows);
    ValueVector doubleVector = keep(TestVectors.integers(state, governor, scope, 8, doubles));
    ValueVector floatVector = keep(TestVectors.integers(state, governor, scope, 4, floats));
    for (AggregateKind kind : List.of(AggregateKind.SUM, AggregateKind.AVG)) {
      cases.add(new Case(kind, PhysicalTypeId.DOUBLE, doubleVector, INT64));
      cases.add(new Case(kind, PhysicalTypeId.FLOAT, floatVector, INT64));
      cases.add(
          new Case(kind, PhysicalTypeId.INT128, wide, kind == AggregateKind.SUM ? INT128 : INT64));
    }
    cases.add(new Case(AggregateKind.COUNT_STAR, null, null, INT64));
    ValueVector boolVector = keep(TestVectors.bools(state, governor, scope, bools));
    ValueVector stringVector = keep(TestVectors.strings(state, governor, scope, strings));
    for (AggregateKind kind : List.of(AggregateKind.MIN, AggregateKind.MAX)) {
      cases.add(new Case(kind, PhysicalTypeId.BOOL, boolVector, VectorLayout.booleanLayout(true)));
      cases.add(new Case(kind, PhysicalTypeId.INT128, wide, INT128));
      cases.add(new Case(kind, PhysicalTypeId.UINT128, wide, INT128));
      cases.add(new Case(kind, PhysicalTypeId.STRING, stringVector, null));
    }
    int areas = 3;
    int groups = 4;
    int tuples = 48;
    int[][] batchAreas = new int[3][tuples];
    int[][] batchGroups = new int[3][tuples];
    int[][] batchPositions = new int[3][tuples];
    for (int b = 0; b < 3; b++) {
      for (int t = 0; t < tuples; t++) {
        batchAreas[b][t] = random.nextInt(areas);
        batchGroups[b][t] = random.nextInt(groups);
        // Rows from 1, so the argument's view is read at a nonzero base below.
        batchPositions[b][t] = random.nextInt(rows - 1);
      }
    }
    for (Case c : cases) {
      // A one-row offset window: view row r is buffer row r + 1.
      if (c.argument() != null) {
        c.argument().setBaseAndCount(1, rows - 1);
      }
      // Also every tuple in area 0, the one-area grouping of a batch whose groups share a chunk.
      for (int spread = 0; spread < 2; spread++) {
        for (long multiplicity : new long[] {1, 3}) {
          Area[] batched = new Area[areas];
          Area[] perRow = new Area[areas];
          for (int a = 0; a < areas; a++) {
            batched[a] = new Area(c.kind(), c.type(), groups);
            perRow[a] = new Area(c.kind(), c.type(), groups);
          }
          AggregateFunction function = batched[0].function;
          AggregateEntries entries = new AggregateEntries(CAPACITY);
          int[] one = new int[1];
          for (int a = 0; a < areas; a++) {
            entries.defineSlot(a, batched[a].region, 8, groups, batched[a].store);
          }
          String name = c.kind() + " " + c.type() + " x" + multiplicity + " spread " + spread;
          for (int b = 0; b < 3; b++) {
            for (int t = 0; t < tuples; t++) {
              entries.point(t, spread == 0 ? batchAreas[b][t] : 0, batchGroups[b][t]);
            }
            function.updateEach(
                entries,
                tuples,
                c.argument() == null ? null : c.argument().view(),
                batchPositions[b],
                multiplicity);
            for (int t = 0; t < tuples; t++) {
              Area reference = perRow[spread == 0 ? batchAreas[b][t] : 0].at(0, batchGroups[b][t]);
              one[0] = batchPositions[b][t];
              reference.function.updateAll(
                  reference.entries,
                  0,
                  c.argument(),
                  // COUNT counts the selection, so the reference selects the one row.
                  SelectionVector.all(one[0], 1),
                  one,
                  1,
                  multiplicity);
            }
            for (int a = 0; a < areas; a++) {
              for (int g = 0; g < groups; g++) {
                assertEquals(
                    result(perRow[a].at(0, g), 0, c.out()),
                    result(batched[a].at(0, g), 0, c.out()),
                    name + " batch " + b + " area " + a + " group " + g);
              }
            }
          }
        }
      }
      if (c.argument() != null) {
        c.argument().setBaseAndCount(0, rows);
      }
    }
  }

  /**
   * Null-free one-entry batches of every integer width, signed and unsigned, with each width's
   * extremes, over contiguous and gapped positions, leave the state of single-row offers (the batch
   * extreme).
   */
  @Test
  void integerBatchExtremesLeaveTheStateOfRowByRowOffers() {
    SplittableRandom random = new SplittableRandom(13514);
    int rows = CAPACITY;
    PhysicalTypeId[][] types = {
      {PhysicalTypeId.INT8, PhysicalTypeId.UINT8},
      {PhysicalTypeId.INT16, PhysicalTypeId.UINT16},
      {PhysicalTypeId.INT32, PhysicalTypeId.UINT32},
      {PhysicalTypeId.INT64, PhysicalTypeId.UINT64}
    };
    int[] widths = {1, 2, 4, 8};
    // Contiguous ranges, one single row, and a gapped batch, in that order.
    int[][] batches = {
      range(20),
      java.util.stream.IntStream.range(20, 27).toArray(),
      new int[] {40},
      java.util.stream.IntStream.range(5, rows).toArray(),
      random.ints(0, rows).distinct().limit(25).sorted().toArray()
    };
    for (int w = 0; w < widths.length; w++) {
      long top = widths[w] == 8 ? Long.MAX_VALUE : (1L << (8 * widths[w] - 1)) - 1;
      Long[] values = new Long[rows];
      for (int i = 0; i < rows; i++) {
        values[i] =
            switch (random.nextInt(6)) {
              case 0 -> top;
              case 1 -> -top - 1;
              case 2 -> -1L;
              case 3 -> 0L;
              default -> random.nextLong();
            };
      }
      // Ascending values too, so each batch's maximum is its last row and its minimum its first.
      Long[] ascending = new Long[rows];
      for (int i = 0; i < rows; i++) {
        ascending[i] = (long) i;
      }
      for (Long[] column : List.of(values, ascending)) {
        ValueVector argument =
            keep(TestVectors.integers(state, governor, scope, widths[w], column));
        assertFalse(argument.view().mayHaveNulls());
        for (PhysicalTypeId type : types[w]) {
          for (AggregateKind kind : List.of(AggregateKind.MIN, AggregateKind.MAX)) {
            assertBatchesMatchRows(
                kind, type, argument, VectorLayout.fixedWidth(widths[w], true), batches, 1);
          }
        }
      }
    }
  }

  /**
   * The one-entry integer path seeds an unseen entry from its first valid row and then runs the
   * extreme loop. An all-null batch leaves the entry unseen, leading nulls are skipped, and a seen
   * entry changes only when a row beats it, for every width and signedness.
   */
  @Test
  void oneEntryIntegerOffersSeedFromTheFirstValidRow() {
    PhysicalTypeId[][] types = {
      {PhysicalTypeId.INT8, PhysicalTypeId.UINT8},
      {PhysicalTypeId.INT16, PhysicalTypeId.UINT16},
      {PhysicalTypeId.INT32, PhysicalTypeId.UINT32},
      {PhysicalTypeId.INT64, PhysicalTypeId.UINT64}
    };
    int[] widths = {1, 2, 4, 8};
    Long[] values = {null, null, null, null, 3L, null, -1L, 5L, 0L, null, 7L, -2L, 3L};
    // All null, leading nulls then values, one null row, values worse and better than the state.
    int[][] batches = {{0, 1, 2}, {3, 4, 5, 6}, {9}, {8, 12}, {7, 10, 11}};
    for (int w = 0; w < widths.length; w++) {
      ValueVector argument = keep(TestVectors.integers(state, governor, scope, widths[w], values));
      assertTrue(argument.view().mayHaveNulls());
      for (PhysicalTypeId type : types[w]) {
        for (AggregateKind kind : List.of(AggregateKind.MIN, AggregateKind.MAX)) {
          assertBatchesMatchRows(
              kind, type, argument, VectorLayout.fixedWidth(widths[w], true), batches, 1);
        }
      }
    }
  }

  private void assertBatchesMatchRows(
      AggregateKind kind,
      PhysicalTypeId type,
      ValueVector argument,
      VectorLayout layout,
      int[][] batches,
      long multiplicity) {
    Area batched = new Area(kind, type, 1).at(0, 0);
    Area perRow = new Area(kind, type, 1).at(0, 0);
    int[] one = new int[1];
    for (int[] batch : batches) {
      int[] positions = batch;
      batched.function.updateAll(
          batched.entries,
          0,
          argument,
          SelectionVector.all(0, argument.view().count()),
          positions,
          positions.length,
          multiplicity);
      for (int position : positions) {
        one[0] = position;
        perRow.function.updateEach(perRow.entries, 1, argument.view(), one, multiplicity);
      }
      assertEquals(result(perRow, 0, layout), result(batched, 0, layout), kind + " " + type);
    }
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

  // ---------------------------------------------------------------------------------------------
  // Integer widths.

  /** An integer argument width: its physical type, byte width, and signedness. */
  private record Width(PhysicalTypeId type, int bytes, boolean signed) {
    BigInteger min() {
      return signed ? BigInteger.ONE.shiftLeft(bytes * 8 - 1).negate() : BigInteger.ZERO;
    }

    BigInteger max() {
      return BigInteger.ONE.shiftLeft(signed ? bytes * 8 - 1 : bytes * 8).subtract(BigInteger.ONE);
    }

    /** The logical value of the width's bits in the low bits of {@code bits}. */
    BigInteger value(long bits) {
      int shift = 64 - bytes * 8;
      return signed
          ? BigInteger.valueOf((bits << shift) >> shift)
          : new BigInteger(Long.toUnsignedString((bits << shift) >>> shift));
    }

    VectorLayout layout() {
      return VectorLayout.fixedWidth(bytes, true);
    }
  }

  private static final List<Width> WIDTHS =
      List.of(
          new Width(PhysicalTypeId.INT8, 1, true),
          new Width(PhysicalTypeId.INT16, 2, true),
          new Width(PhysicalTypeId.INT32, 4, true),
          new Width(PhysicalTypeId.INT64, 8, true),
          new Width(PhysicalTypeId.UINT8, 1, false),
          new Width(PhysicalTypeId.UINT16, 2, false),
          new Width(PhysicalTypeId.UINT32, 4, false),
          new Width(PhysicalTypeId.UINT64, 8, false));

  /** A MIN or MAX result of {@code width} as its logical value, or null. */
  private BigInteger integerResult(Area area, Width width) {
    Object value = result(area, 0, width.layout());
    return value == null ? null : width.value(((Number) value).longValue());
  }

  private static double average(BigInteger sum, long count) {
    return new BigDecimal(sum)
        .divide(BigDecimal.valueOf(count), MathContext.DECIMAL128)
        .doubleValue();
  }

  /**
   * Every width's SUM (signed widths), AVG, MIN and MAX over the width's maximum, minimum and 3
   * with nulls and a repeat: per entry, over a whole batch, combined, and over the distinct values.
   */
  @Test
  void everyIntegerWidthSumsAveragesAndOrdersHandCheckedRows() {
    for (Width width : WIDTHS) {
      long max = width.max().longValue();
      long min = width.min().longValue();
      ValueVector values =
          keep(TestVectors.integers(state, governor, scope, width.bytes(), max, null, min, 3L, 3L));
      int[] positions = range(5);
      List<AggregateKind> kinds =
          width.signed()
              ? List.of(AggregateKind.SUM, AggregateKind.AVG, AggregateKind.MIN, AggregateKind.MAX)
              : List.of(AggregateKind.AVG, AggregateKind.MIN, AggregateKind.MAX);
      // Rows 0, 2, 4 (max, min, 3) form group 0; rows 1, 3 (null, 3) form group 1.
      BigInteger groupSum = width.max().add(width.min()).add(BigInteger.valueOf(3));
      BigInteger allSum = groupSum.add(BigInteger.valueOf(3));
      for (AggregateKind kind : kinds) {
        String label = kind + " " + width.type();
        Area each = new Area(kind, width.type(), 2);
        for (int i = 0; i < 5; i++) {
          each.at(i, i % 2);
        }
        each.function.updateEach(each.entries, 5, values.view(), positions, 3);
        Area group0 = new Area(kind, width.type(), 1).at(0, 0);
        group0.function.combine(group0.entries, 0, each.entries, 0);
        Area group1 = new Area(kind, width.type(), 1).at(0, 0);
        group1.function.combine(group1.entries, 0, each.entries, 1);
        Area all = new Area(kind, width.type(), 1).at(0, 0);
        all.function.updateAll(all.entries, 0, values, SelectionVector.all(0, 5), positions, 5, 3);
        Area combined = new Area(kind, width.type(), 1).at(0, 0);
        combined.function.combine(combined.entries, 0, group0.entries, 0);
        combined.function.combine(combined.entries, 0, group1.entries, 0);
        // The DISTINCT path passes narrow values sign-extended, as the hash-table reader does.
        Area distinct = new Area(kind, width.type(), 1).at(0, 0);
        for (long value : new long[] {max, min, 3}) {
          long widened =
              switch (width.bytes()) {
                case 1 -> (byte) value;
                case 2 -> (short) value;
                case 4 -> (int) value;
                default -> value;
              };
          distinct.function.addValue(distinct.entries, 0, widened);
        }
        switch (kind) {
          case SUM -> {
            assertEquals(
                groupSum.multiply(BigInteger.valueOf(3)), result(group0, 0, INT128), label);
            assertEquals(BigInteger.valueOf(9), result(group1, 0, INT128), label);
            assertEquals(allSum.multiply(BigInteger.valueOf(3)), result(all, 0, INT128), label);
            assertEquals(allSum.multiply(BigInteger.valueOf(3)), result(combined, 0, INT128));
            assertEquals(groupSum, result(distinct, 0, INT128), label);
          }
          case AVG -> {
            assertEquals(average(groupSum, 3), result(group0, 0, INT64), label);
            assertEquals(3.0, result(group1, 0, INT64), label);
            assertEquals(average(allSum, 4), result(all, 0, INT64), label);
            assertEquals(average(allSum, 4), result(combined, 0, INT64), label);
            assertEquals(average(groupSum, 3), result(distinct, 0, INT64), label);
          }
          case MIN, MAX -> {
            BigInteger best = kind == AggregateKind.MIN ? width.min() : width.max();
            assertEquals(best, integerResult(group0, width), label);
            assertEquals(BigInteger.valueOf(3), integerResult(group1, width), label);
            assertEquals(best, integerResult(all, width), label);
            assertEquals(best, integerResult(combined, width), label);
            assertEquals(best, integerResult(distinct, width), label);
          }
          default -> throw new AssertionError(kind);
        }
        Area empty = new Area(kind, width.type(), 1).at(0, 0);
        assertEquals(null, result(empty, 0, kind == AggregateKind.SUM ? INT128 : width.layout()));
      }
    }
  }

  /**
   * Native {@code AVG} over {@code UINT64} 2^64 - 1 and 2^64 - 3: the uint128 sum 2^65 - 4 becomes
   * the long double {@code 1 * UINT64_MAX + (2^64 - 4)} = 2^65 - 5, rounded to 64 bits as 2^65 - 4
   * (a tie to even), halved to 2^64 - 2, and rounded to the double 2^64.
   */
  @Test
  void unsignedAverageAccumulatesWithoutOverflowAsNativeDoes() {
    ValueVector uint64s = keep(TestVectors.integers(state, governor, scope, 8, -1L, -3L, null));
    double twoPow64 = 0x1p64;
    Area each = new Area(AggregateKind.AVG, PhysicalTypeId.UINT64, 1);
    each.at(0, 0).at(1, 0).at(2, 0);
    each.function.updateEach(each.entries, 3, uint64s.view(), range(3), 1);
    assertEquals(twoPow64, result(each, 0, INT64));
    Area all = new Area(AggregateKind.AVG, PhysicalTypeId.UINT64, 1).at(0, 0);
    all.function.updateAll(all.entries, 0, uint64s, SelectionVector.all(0, 3), range(3), 3, 5);
    assertEquals(twoPow64, result(all, 0, INT64));
    Area distinct = new Area(AggregateKind.AVG, PhysicalTypeId.UINT64, 1).at(0, 0);
    distinct.function.addValue(distinct.entries, 0, -1L);
    distinct.function.addValue(distinct.entries, 0, -3L);
    assertEquals(twoPow64, result(distinct, 0, INT64));
    // Three times 2^61 rows of 2^64 - 1: the sum nears 2^127, the count stays below 2^63.
    Area large = new Area(AggregateKind.AVG, PhysicalTypeId.UINT64, 1).at(0, 0);
    for (int i = 0; i < 3; i++) {
      large.function.updateEach(large.entries, 1, uint64s.view(), new int[] {0}, 1L << 61);
    }
    Area merged = new Area(AggregateKind.AVG, PhysicalTypeId.UINT64, 1).at(0, 0);
    merged.function.combine(merged.entries, 0, large.entries, 0);
    merged.function.combine(merged.entries, 0, all.entries, 0);
    assertEquals(twoPow64, result(large, 0, INT64));
    assertEquals(twoPow64, result(merged, 0, INT64));
    // Narrow unsigned widths: 2^32 - 1 and 2^32 - 3, and 255, 254 and 1.
    ValueVector uint32s =
        keep(TestVectors.integers(state, governor, scope, 4, 0xFFFF_FFFFL, 0xFFFF_FFFDL));
    Area uint32 = new Area(AggregateKind.AVG, PhysicalTypeId.UINT32, 1).at(0, 0);
    uint32.function.updateAll(
        uint32.entries, 0, uint32s, SelectionVector.all(0, 2), range(2), 2, 1);
    assertEquals(4294967294.0, result(uint32, 0, INT64));
    ValueVector uint8s = keep(TestVectors.integers(state, governor, scope, 1, 255L, 254L, 1L));
    Area uint8 = new Area(AggregateKind.AVG, PhysicalTypeId.UINT8, 1).at(0, 0);
    uint8.function.updateAll(uint8.entries, 0, uint8s, SelectionVector.all(0, 3), range(3), 3, 1);
    assertEquals(170.0, result(uint8, 0, INT64));
  }

  @Test
  void unsignedMinAndMaxOrderAboveTheSignedRange() {
    ValueVector uint8s = keep(TestVectors.integers(state, governor, scope, 1, 1L, 128L, 255L));
    Width uint8 = WIDTHS.get(4);
    Width uint64 = WIDTHS.get(7);
    ValueVector uint64s =
        keep(TestVectors.integers(state, governor, scope, 8, Long.MIN_VALUE, -1L, 1L, -2L));
    for (AggregateKind kind : List.of(AggregateKind.MIN, AggregateKind.MAX)) {
      Area bytes = new Area(kind, PhysicalTypeId.UINT8, 1).at(0, 0);
      bytes.function.updateAll(bytes.entries, 0, uint8s, SelectionVector.all(0, 3), range(3), 3, 1);
      assertEquals(
          BigInteger.valueOf(kind == AggregateKind.MIN ? 1 : 255), integerResult(bytes, uint8));
      Area longs = new Area(kind, PhysicalTypeId.UINT64, 1).at(0, 0);
      longs.function.updateAll(
          longs.entries, 0, uint64s, SelectionVector.all(0, 4), range(4), 4, 1);
      assertEquals(
          kind == AggregateKind.MIN ? BigInteger.ONE : uint64.max(), integerResult(longs, uint64));
    }
  }

  /**
   * Seeded random values of every integer width, extremes and ties included, through every update
   * path: MIN and MAX equal the minimum and maximum found pairwise with the comparison definitions.
   */
  @Test
  void minAndMaxAgreeWithTheComparisonDefinitionsForEveryIntegerWidth() {
    SplittableRandom random = new SplittableRandom(121);
    for (Width width : WIDTHS) {
      Long[] values = new Long[64];
      for (int i = 0; i < values.length; i++) {
        if (i % 9 == 4) {
          continue;
        }
        long value =
            switch (i) {
              case 0 -> width.max().longValue();
              case 1 -> width.min().longValue();
              case 2, 3 -> 0L;
              default -> i % 5 == 0 && values[i - 1] != null ? values[i - 1] : random.nextLong();
            };
        values[i] = value;
      }
      // Shuffle the extremes in, so neither stays first.
      for (int i = values.length - 1; i > 0; i--) {
        int j = random.nextInt(i + 1);
        Long swap = values[i];
        values[i] = values[j];
        values[j] = swap;
      }
      ValueVector vector =
          keep(TestVectors.integers(state, governor, scope, width.bytes(), values));
      for (AggregateKind kind : List.of(AggregateKind.MIN, AggregateKind.MAX)) {
        boolean minimum = kind == AggregateKind.MIN;
        Long best = null;
        for (Long value : values) {
          if (value != null && (best == null || wins(width, minimum, value, best))) {
            best = value;
          }
        }
        BigInteger expected = width.value(best);
        String label = kind + " " + width.type();
        Area perRow = new Area(kind, width.type(), 1).at(0, 0);
        int[] one = new int[1];
        for (int i = 0; i < values.length; i++) {
          one[0] = i;
          perRow.function.updateEach(perRow.entries, 1, vector.view(), one, 1);
        }
        assertEquals(expected, integerResult(perRow, width), label + " updateEach");
        Area batch = new Area(kind, width.type(), 1).at(0, 0);
        batch.function.updateAll(
            batch.entries, 0, vector, SelectionVector.all(0, 64), range(64), 64, 1);
        assertEquals(expected, integerResult(batch, width), label + " updateAll");
        Area distinct = new Area(kind, width.type(), 1).at(0, 0);
        for (Long value : values) {
          if (value != null) {
            distinct.function.addValue(distinct.entries, 0, value);
          }
        }
        assertEquals(expected, integerResult(distinct, width), label + " addValue");
      }
    }
  }

  /** Whether {@code candidate} beats {@code best} under the width's scalar comparison. */
  private static boolean wins(Width width, boolean minimum, long candidate, long best) {
    return switch (width.type()) {
      case INT8 ->
          minimum
              ? ComparisonDefinitions.lessThanInt8((byte) candidate, (byte) best)
              : ComparisonDefinitions.greaterThanInt8((byte) candidate, (byte) best);
      case INT16 ->
          minimum
              ? ComparisonDefinitions.lessThanInt16((short) candidate, (short) best)
              : ComparisonDefinitions.greaterThanInt16((short) candidate, (short) best);
      case INT32 ->
          minimum
              ? ComparisonDefinitions.lessThanInt32((int) candidate, (int) best)
              : ComparisonDefinitions.greaterThanInt32((int) candidate, (int) best);
      case INT64 ->
          minimum
              ? ComparisonDefinitions.lessThanInt64(candidate, best)
              : ComparisonDefinitions.greaterThanInt64(candidate, best);
      case UINT8 ->
          minimum
              ? ComparisonDefinitions.lessThanUInt8((byte) candidate, (byte) best)
              : ComparisonDefinitions.greaterThanUInt8((byte) candidate, (byte) best);
      case UINT16 ->
          minimum
              ? ComparisonDefinitions.lessThanUInt16((short) candidate, (short) best)
              : ComparisonDefinitions.greaterThanUInt16((short) candidate, (short) best);
      case UINT32 ->
          minimum
              ? ComparisonDefinitions.lessThanUInt32((int) candidate, (int) best)
              : ComparisonDefinitions.greaterThanUInt32((int) candidate, (int) best);
      case UINT64 ->
          minimum
              ? ComparisonDefinitions.lessThanUInt64(candidate, best)
              : ComparisonDefinitions.greaterThanUInt64(candidate, best);
      default -> throw new AssertionError(width);
    };
  }

  // FLOAT and DOUBLE aggregates.

  private ValueVector doubles(double... values) {
    Long[] bits = new Long[values.length];
    for (int i = 0; i < values.length; i++) {
      bits[i] = Double.doubleToRawLongBits(values[i]);
    }
    return keep(TestVectors.integers(state, governor, scope, 8, bits));
  }

  private ValueVector floats(float... values) {
    Long[] bits = new Long[values.length];
    for (int i = 0; i < values.length; i++) {
      bits[i] = (long) Float.floatToRawIntBits(values[i]);
    }
    return keep(TestVectors.integers(state, governor, scope, 4, bits));
  }

  /** The written floating result's raw bits, or {@code null}. */
  private Long floatingResult(Area area, int width) {
    Object raw = result(area, 0, VectorLayout.fixedWidth(width, true));
    if (raw == null) {
      return null;
    }
    return raw instanceof Double d ? Double.doubleToRawLongBits(d) : ((Number) raw).longValue();
  }

  /**
   * A value of multiplicity {@code m} is one term {@code value * m} of a compensated sum, where
   * native adds it {@code m} times: {@code 1e16} plus {@code 1.0} three times is {@code 1e16 + 3}
   * rounded once, not {@code 1e16}.
   */
  @Test
  void floatingSumsAddValueTimesMultiplicityCompensated() {
    Area sum = new Area(AggregateKind.SUM, PhysicalTypeId.DOUBLE, 1).at(0, 0);
    ValueVector values = doubles(1e16, 1.0);
    sum.function.updateEach(sum.entries, 1, values.view(), new int[] {0}, 1);
    sum.function.updateEach(sum.entries, 1, values.view(), new int[] {1}, 3);
    assertEquals(Double.doubleToRawLongBits(1e16 + 3.0), floatingResult(sum, 8));

    Area compensated = new Area(AggregateKind.SUM, PhysicalTypeId.DOUBLE, 1).at(0, 0);
    ValueVector cancelling = doubles(1e16, 1.0, -1e16, 1.0);
    for (int i = 0; i < 4; i++) {
      compensated.function.updateEach(compensated.entries, 1, cancelling.view(), new int[] {i}, 1);
    }
    assertEquals(Double.doubleToRawLongBits(2.0), floatingResult(compensated, 8));

    Area avg = new Area(AggregateKind.AVG, PhysicalTypeId.FLOAT, 1).at(0, 0);
    ValueVector small = floats(0.1f, 0.2f);
    avg.function.updateAll(
        avg.entries, 0, small, SelectionVector.all(0, 2), new int[] {0, 1}, 2, 2);
    double expected = (((double) 0.1f) * 2 + ((double) 0.2f) * 2) / 4;
    assertEquals(Double.doubleToRawLongBits(expected), floatingResult(avg, 8));
  }

  /**
   * {@code MIN} and {@code MAX} order by {@link Double#compare}, so a NaN orders after +inf
   * whatever its position, and the result is the canonical NaN. Native gives {@code MIN} 2.0 and
   * {@code MAX} 2.0 for 1.0, NaN, 2.0.
   */
  @Test
  void nanOrdersAfterInfinityWhateverItsPosition() {
    double negativeNan = Double.longBitsToDouble(0xfff0000000000123L);
    double[][] orders = {{1.0, Double.NaN, 2.0}, {Double.NaN, 1.0}, {2.0, negativeNan, 1.0}};
    double[] minimums = {1.0, 1.0, 1.0};
    for (int o = 0; o < orders.length; o++) {
      ValueVector values = doubles(orders[o]);
      assertEquals(
          Double.doubleToRawLongBits(minimums[o]),
          offeredOneByOne(AggregateKind.MIN, values, orders[o].length),
          "MIN " + o);
      assertEquals(
          0x7ff8000000000000L,
          offeredOneByOne(AggregateKind.MAX, values, orders[o].length),
          "MAX " + o);
    }
  }

  @Test
  void signedZerosFollowTheTotalOrder() {
    for (double[] order : new double[][] {{0.0, -0.0}, {-0.0, 0.0}}) {
      ValueVector values = doubles(order);
      assertEquals(Double.doubleToRawLongBits(-0.0), offeredOneByOne(AggregateKind.MIN, values, 2));
      assertEquals(Double.doubleToRawLongBits(0.0), offeredOneByOne(AggregateKind.MAX, values, 2));
    }
    // Negative values and a negative zero give native's results.
    ValueVector values = doubles(-1.0, -0.0);
    assertEquals(Double.doubleToRawLongBits(-1.0), offeredOneByOne(AggregateKind.MIN, values, 2));
    assertEquals(Double.doubleToRawLongBits(-0.0), offeredOneByOne(AggregateKind.MAX, values, 2));
  }

  /** The {@code DOUBLE} result bits of offering rows {@code 0..count-1} one at a time. */
  private Long offeredOneByOne(AggregateKind kind, ValueVector values, int count) {
    Area area = new Area(kind, PhysicalTypeId.DOUBLE, 1).at(0, 0);
    for (int row = 0; row < count; row++) {
      area.function.updateEach(area.entries, 1, values.view(), new int[] {row}, 1);
    }
    return floatingResult(area, 8);
  }

  /**
   * Seeded {@code FLOAT} and {@code DOUBLE} values with NaNs of both signs and several payloads,
   * signed zeros and infinities: in several input orders, offered one by one, as whole batches and
   * split in two areas combined in both directions, {@code MIN} and {@code MAX} give the first and
   * last value under {@link Float#compare} and {@link Double#compare}, a NaN as the canonical NaN.
   */
  @Test
  void floatingMinAndMaxAreTheTotalOrderExtremesInEveryOrder() {
    SplittableRandom random = new SplittableRandom(13515);
    double[] specials = {
      Double.NaN,
      Double.longBitsToDouble(0xfff8000000000000L),
      Double.longBitsToDouble(0x7ff0000000000001L),
      0.0,
      -0.0,
      Double.POSITIVE_INFINITY,
      Double.NEGATIVE_INFINITY
    };
    for (int round = 0; round < 40; round++) {
      int rows = 1 + random.nextInt(24);
      boolean withNan = round % 2 == 0;
      double[] doubles = new double[rows];
      float[] floats = new float[rows];
      for (int i = 0; i < rows; i++) {
        double value =
            random.nextInt(3) == 0
                ? specials[random.nextInt(specials.length)]
                : random.nextInt(-8, 8) / 2.0;
        if (!withNan && Double.isNaN(value)) {
          value = -0.0;
        }
        doubles[i] = value;
        floats[i] =
            Double.isNaN(value)
                ? Float.intBitsToFloat(
                    (int) (Double.doubleToRawLongBits(value) >>> 32) | 0x7f800001)
                : (float) value;
      }
      double[] sortedDoubles = doubles.clone();
      java.util.Arrays.sort(sortedDoubles);
      float[] sortedFloats = floats.clone();
      java.util.Arrays.sort(sortedFloats);
      long[] doubleExpected = {
        Double.doubleToLongBits(sortedDoubles[0]), Double.doubleToLongBits(sortedDoubles[rows - 1])
      };
      long[] floatExpected = {
        Float.floatToIntBits(sortedFloats[0]), Float.floatToIntBits(sortedFloats[rows - 1])
      };
      for (int shuffle = 0; shuffle < 3; shuffle++) {
        int[] order = shuffled(random, rows);
        double[] doubleInput = new double[rows];
        float[] floatInput = new float[rows];
        for (int i = 0; i < rows; i++) {
          doubleInput[i] = doubles[order[i]];
          floatInput[i] = floats[order[i]];
        }
        List<AggregateKind> kinds = List.of(AggregateKind.MIN, AggregateKind.MAX);
        for (int k = 0; k < 2; k++) {
          String context = "round " + round + " shuffle " + shuffle + " " + kinds.get(k);
          for (Long bits :
              floatingExtremes(kinds.get(k), PhysicalTypeId.DOUBLE, doubles(doubleInput), 8)) {
            assertEquals(doubleExpected[k], bits, context + " DOUBLE");
          }
          for (Long bits :
              floatingExtremes(kinds.get(k), PhysicalTypeId.FLOAT, floats(floatInput), 4)) {
            assertEquals(floatExpected[k], bits, context + " FLOAT");
          }
        }
      }
    }
  }

  /**
   * The result bits of {@code kind} over every row of {@code values}: offered one by one, as one
   * batch, and split in two halves combined into the first and into the second.
   */
  private List<Long> floatingExtremes(
      AggregateKind kind, PhysicalTypeId type, ValueVector values, int width) {
    int rows = values.count();
    Area oneByOne = new Area(kind, type, 1).at(0, 0);
    for (int row = 0; row < rows; row++) {
      oneByOne.function.updateEach(oneByOne.entries, 1, values.view(), new int[] {row}, 1);
    }
    Area batch = new Area(kind, type, 1).at(0, 0);
    batch.function.updateAll(
        batch.entries, 0, values, SelectionVector.all(0, rows), range(rows), rows, 1);
    List<Long> results = new ArrayList<>();
    results.add(floatingResult(oneByOne, width));
    results.add(floatingResult(batch, width));
    for (boolean intoFirst : new boolean[] {true, false}) {
      Area left = new Area(kind, type, 1).at(0, 0);
      Area right = new Area(kind, type, 1).at(0, 0);
      for (int row = 0; row < rows; row++) {
        Area half = row < rows / 2 ? left : right;
        half.function.updateEach(half.entries, 1, values.view(), new int[] {row}, 1);
      }
      if (intoFirst) {
        left.function.combine(left.entries, 0, right.entries, 0);
        results.add(floatingResult(left, width));
      } else {
        right.function.combine(right.entries, 0, left.entries, 0);
        results.add(floatingResult(right, width));
      }
    }
    return results;
  }

  private static int[] shuffled(SplittableRandom random, int rows) {
    int[] order = range(rows);
    for (int i = rows - 1; i > 0; i--) {
      int j = random.nextInt(i + 1);
      int swap = order[i];
      order[i] = order[j];
      order[j] = swap;
    }
    return order;
  }

  /** {@code DISTINCT} inputs arrive as raw bits; a combine adds partial {@code double} sums. */
  @Test
  void floatingDistinctValuesAndCombinesUseRawBits() {
    Area left = new Area(AggregateKind.SUM, PhysicalTypeId.FLOAT, 1).at(0, 0);
    left.function.addValue(left.entries, 0, Float.floatToRawIntBits(1.5f));
    Area right = new Area(AggregateKind.SUM, PhysicalTypeId.FLOAT, 1).at(0, 0);
    right.function.addValue(right.entries, 0, Float.floatToRawIntBits(-0.25f));
    left.function.combine(left.entries, 0, right.entries, 0);
    assertEquals(Double.doubleToRawLongBits(1.25), floatingResult(left, 8));
    Area max = new Area(AggregateKind.MAX, PhysicalTypeId.FLOAT, 1).at(0, 0);
    max.function.addValue(max.entries, 0, Float.floatToRawIntBits(-0.0f));
    assertEquals((long) Float.floatToRawIntBits(-0.0f), floatingResult(max, 4));
    Area empty = new Area(AggregateKind.AVG, PhysicalTypeId.DOUBLE, 1).at(0, 0);
    assertEquals(null, floatingResult(empty, 8));
  }
}
