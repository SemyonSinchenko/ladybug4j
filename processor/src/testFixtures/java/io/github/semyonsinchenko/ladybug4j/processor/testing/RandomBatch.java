package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.IntFunction;

/**
 * A seeded random batch and its matching rows, for differential tests of the vector evaluators
 * against {@link RowReferenceEvaluator}. Chunk 0 is an unflat row domain holding the unflat
 * columns; chunk 1, present when flat columns are requested, is a flat chunk whose single selected
 * row is read by every row.
 *
 * <p>Each seed varies the capacity (including one row and a partial final batch), the row count
 * (including empty), the window base of every unflat vector (a non-zero base is a sliced window),
 * the selection form and density, the null density per column, empty, prefix, multibyte, and
 * date-like strings, and garbage UTF-8 offsets at unselected rows, which no kernel may read.
 *
 * <p>{@link #rows()} holds one row per selected position, in ascending position order, keyed by the
 * columns' unique names.
 */
public final class RandomBatch implements AutoCloseable {

  /**
   * One generated column: the unique name rows key it by, and its complete logical type, which a
   * decimal needs for its precision and scale.
   */
  public record Column(String uniqueName, LogicalType logicalType) {

    /** A column of a type without parameters. */
    public Column(String uniqueName, LogicalTypeId type) {
      this(uniqueName, LogicalType.of(type));
    }

    /** The column's logical type ID. */
    public LogicalTypeId type() {
      return logicalType.id();
    }
  }

  private static final String[] STRINGS = {
    "",
    "a",
    "ab",
    "abc",
    "b",
    "é",
    "z",
    "日本",
    "🦋",
    "ab🦋",
    "2020-01-01",
    " 1999-12-31 ",
    "2000/2/29",
    "1970-1-1",
    "abcdefghijklmnopqrstuvwxyz",
  };
  private static final String[] INVALID_DATES = {"1990-13-01", "2021-02-29", "x", "2020-1"};

  private final List<DataChunk> chunks = new ArrayList<>();
  private final List<Map<String, Object>> rows = new ArrayList<>();
  private final int[] positions;
  private final SelectionForm form;
  private final int rowCount;
  private final int base;
  private SelectionVector selection;

  private RandomBatch(SelectionForm form, int rowCount, int base, int[] positions) {
    this.form = form;
    this.rowCount = rowCount;
    this.base = base;
    this.positions = positions;
  }

  /**
   * Generates the batch of {@code seed}. When {@code invalidDates} is set, some date-like strings
   * are unparsable.
   */
  public static RandomBatch generate(
      long seed,
      List<Column> unflat,
      List<Column> flat,
      boolean invalidDates,
      MemoryGovernor governor,
      MemoryScope scope) {
    // Sequential seeds give java.util.Random correlated first draws: every seed of 0..199 chose
    // the same capacity. A multiplicative scramble spreads them over every batch shape.
    Random random = new Random(seed * 0x9E3779B97F4A7C15L + 0x632BE59BD9B4E019L);
    int[] capacities = {1, 2, 7, 63, 64, 65, 130, 2048};
    int capacity = capacities[random.nextInt(capacities.length)];
    int base = random.nextInt(4) == 0 ? random.nextInt(Math.min(capacity, 9)) : 0;
    int maxRows = capacity - base;
    int rowCount =
        switch (random.nextInt(5)) {
          case 0 -> 0;
          case 1 -> Math.min(1, maxRows);
          case 2 -> Math.max(0, maxRows - 1);
          case 3 -> maxRows;
          default -> random.nextInt(maxRows + 1);
        };
    SelectionForm form = SelectionForm.values()[random.nextInt(3)];
    double density = new double[] {0.1, 0.5, 0.9, 1.0}[random.nextInt(4)];
    int[] positions = choosePositions(random, form, rowCount, density);
    RandomBatch batch = new RandomBatch(form, rowCount, base, positions);
    try {
      for (int i = 0; i < positions.length; i++) {
        batch.rows.add(new LinkedHashMap<>());
      }
      DataChunk chunk = DataChunk.create(capacity, governor, scope);
      batch.chunks.add(chunk);
      for (Column column : unflat) {
        Object[] values = randomValues(random, column.logicalType(), base + rowCount, invalidDates);
        ValueVector vector = vectorOf(column.logicalType(), values, chunk.state(), governor, scope);
        chunk.setVector(chunk.vectorSlots(), vector);
        vector.setBaseAndCount(base, rowCount);
        if (column.type() == LogicalTypeId.STRING) {
          corruptUnselectedPairs(vector, positions, rowCount);
        }
        for (int i = 0; i < positions.length; i++) {
          batch.rows.get(i).put(column.uniqueName(), values[base + positions[i]]);
        }
      }
      batch.installSelection(governor, scope);
      if (!flat.isEmpty()) {
        int flatCapacity = 1 + random.nextInt(6);
        int flatRow = random.nextInt(flatCapacity);
        DataChunk flatChunk = DataChunk.create(flatCapacity, governor, scope);
        batch.chunks.add(flatChunk);
        for (Column column : flat) {
          Object[] values = randomValues(random, column.logicalType(), flatCapacity, invalidDates);
          flatChunk.setVector(
              flatChunk.vectorSlots(),
              vectorOf(column.logicalType(), values, flatChunk.state(), governor, scope));
          for (Map<String, Object> row : batch.rows) {
            row.put(column.uniqueName(), values[flatRow]);
          }
        }
        flatChunk.setFlatSingleValue(flatRow);
        flatChunk.setCount(1);
      }
      return batch;
    } catch (RuntimeException | Error failure) {
      batch.close();
      throw failure;
    }
  }

  /** The ordered chunks: the unflat chunk, then the flat chunk when present. */
  public List<DataChunk> chunks() {
    return chunks;
  }

  /** One row per selected position, in ascending position order. */
  public List<Map<String, Object>> rows() {
    return rows;
  }

  /** The selected positions of the unflat chunk, ascending. */
  public int[] positions() {
    return positions.clone();
  }

  /** The row count of the unflat chunk's domain, selected or not. */
  public int rowCount() {
    return rowCount;
  }

  /** The window base of every unflat vector; non-zero for a sliced, unaligned window. */
  public int base() {
    return base;
  }

  /** The selection form of the unflat chunk. */
  public SelectionForm form() {
    return form;
  }

  /**
   * Re-installs the generated selection of the unflat chunk, for example after a filter refined it.
   */
  public void reselect() {
    DataChunk chunk = chunks.get(0);
    if (selection == null) {
      chunk.selectAll(rowCount);
    } else {
      chunk.setSelection(selection);
      chunk.setCount(positions.length);
    }
  }

  @Override
  public void close() {
    if (selection != null) {
      selection.close();
    }
    for (DataChunk chunk : chunks) {
      chunk.close();
    }
  }

  private void installSelection(MemoryGovernor governor, MemoryScope scope) {
    if (form != SelectionForm.ALL) {
      selection = TestVectors.selection(form, positions, rowCount, governor, scope);
    }
    reselect();
  }

  private static int[] choosePositions(
      Random random, SelectionForm form, int rowCount, double density) {
    if (form == SelectionForm.ALL) {
      int[] all = new int[rowCount];
      for (int i = 0; i < rowCount; i++) {
        all[i] = i;
      }
      return all;
    }
    List<Integer> chosen = new ArrayList<>();
    for (int i = 0; i < rowCount; i++) {
      if (random.nextDouble() < density) {
        chosen.add(i);
      }
    }
    return chosen.stream().mapToInt(Integer::intValue).toArray();
  }

  /** Corrupts the offsets of every pair of adjacent unselected rows inside the window. */
  private static void corruptUnselectedPairs(ValueVector vector, int[] positions, int rowCount) {
    boolean[] selected = new boolean[rowCount];
    for (int position : positions) {
      selected[position] = true;
    }
    for (int row = 0; row + 1 < rowCount; row += 2) {
      if (!selected[row] && !selected[row + 1]) {
        TestVectors.corruptOffsets(vector, row);
      }
    }
  }

  private static final long[] EXTREME_LONGS = {Long.MIN_VALUE, Long.MAX_VALUE, -1L, 0L};

  /** Day counts at the int32 limits and around the epoch. */
  private static final int[] EXTREME_DAYS = {Integer.MIN_VALUE, Integer.MAX_VALUE, -1, 0};

  /**
   * Internal-ID table IDs and offsets: small values plus values with the top bit set, which order
   * above small ones as native {@code uint64_t}. A small pool keeps equal pairs frequent.
   */
  private static final long[] ID_COMPONENTS = {0L, 1L, 2L, Long.MAX_VALUE, Long.MIN_VALUE, -1L};

  /**
   * Floating values (change 122): NaN of both signs, signed zeros, infinities, the extremes, halves
   * between integers, values past the narrow integer ranges, and values rounding to a lower bound
   * or past it, so casts both succeed and fail. {@code FLOAT} columns take them narrowed.
   */
  private static final double[] FLOATING = {
    Double.longBitsToDouble(0xfff8000000000000L),
    Double.longBitsToDouble(0x7ff8000000000000L),
    0.0,
    -0.0,
    Double.POSITIVE_INFINITY,
    Double.NEGATIVE_INFINITY,
    Double.MIN_VALUE,
    Double.MAX_VALUE,
    0.5,
    1.5,
    2.5,
    -2.5,
    127.6,
    255.5,
    0.1,
    3.0,
    -7.0,
    1e10,
    // Change 135.17 (D11): values that round up to a lower bound, and just below it.
    -0.4,
    -0.5,
    -0.6,
    -128.4,
    -128.5,
    -128.6
  };

  private static Object[] randomValues(
      Random random, LogicalType logical, int count, boolean invalidDates) {
    LogicalTypeId type = logical.id();
    double nulls = new double[] {0, 0.1, 0.5, 1.0}[random.nextInt(4)];
    Object[] values = new Object[count];
    for (int i = 0; i < count; i++) {
      if (type != LogicalTypeId.INTERNAL_ID && random.nextDouble() < nulls) {
        continue;
      }
      values[i] =
          switch (type) {
            case INT64 ->
                random.nextInt(16) == 0
                    ? EXTREME_LONGS[random.nextInt(EXTREME_LONGS.length)]
                    : (long) (random.nextInt(9) - 4)
                        * (random.nextInt(8) == 0 ? Long.MAX_VALUE / 4 : 1);
            case DATE ->
                new RowReferenceEvaluator.Date(
                    random.nextInt(16) == 0
                        ? EXTREME_DAYS[random.nextInt(EXTREME_DAYS.length)]
                        : random.nextInt(9) - 4 + 18000);
            case INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, SERIAL ->
                integerValue(random, type);
            case TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ ->
                timestampValue(random, type);
            case INT128, UINT128 -> wideValue(random, type);
            case INTERVAL -> intervalValue(random);
            case DECIMAL -> decimalValue(random, logical);
            case DOUBLE -> FLOATING[random.nextInt(FLOATING.length)];
            case FLOAT -> (float) FLOATING[random.nextInt(FLOATING.length)];
            case BOOL -> random.nextBoolean();
            case STRING ->
                new RowReferenceEvaluator.Str(
                    (invalidDates && random.nextInt(6) == 0
                            ? INVALID_DATES[random.nextInt(INVALID_DATES.length)]
                            : STRINGS[random.nextInt(STRINGS.length)])
                        .getBytes(StandardCharsets.UTF_8));
            case INTERNAL_ID ->
                new InternalId(
                    ID_COMPONENTS[random.nextInt(ID_COMPONENTS.length)],
                    ID_COMPONENTS[random.nextInt(ID_COMPONENTS.length)]);
            default -> throw new IllegalArgumentException(type.name());
          };
    }
    return values;
  }

  /**
   * A value of an integer width other than {@code INT64} (change 121): one of the width's extremes
   * now and then, else a small value, so arithmetic both succeeds and overflows.
   */
  private static RowReferenceEvaluator.Int integerValue(Random random, LogicalTypeId type) {
    boolean unsigned = type.name().startsWith("UINT");
    int bits = type.physicalType().width() * 8;
    BigInteger min = unsigned ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(bits - 1).negate();
    BigInteger max =
        (unsigned ? BigInteger.ONE.shiftLeft(bits) : BigInteger.ONE.shiftLeft(bits - 1))
            .subtract(BigInteger.ONE);
    BigInteger value =
        switch (random.nextInt(16)) {
          case 0 -> min;
          case 1 -> max;
          case 2 -> max.shiftRight(1).add(BigInteger.ONE);
          default -> BigInteger.valueOf(unsigned ? random.nextInt(9) : random.nextInt(9) - 4);
        };
    return new RowReferenceEvaluator.Int(type, value);
  }

  /**
   * A timestamp (change 124): the {@code INT64} limits or a value just past the range where a
   * conversion to µs or ns multiplies without overflow now and then, else a small count of seconds,
   * days or years near the epoch, of either sign, with a remainder below each unit, so casts both
   * truncate, floor and overflow and mixed comparisons meet equal values.
   */
  /**
   * Field extremes, equal values of different spelling, and small mixed-sign values, with operands
   * that overflow on addition or multiplication and that divide with carries.
   */
  private static RowReferenceEvaluator.Interval intervalValue(Random random) {
    int choice = random.nextInt(8);
    if (choice == 0) {
      return new RowReferenceEvaluator.Interval(
          INTERVAL_INTS[random.nextInt(INTERVAL_INTS.length)],
          INTERVAL_INTS[random.nextInt(INTERVAL_INTS.length)],
          INTERVAL_LONGS[random.nextInt(INTERVAL_LONGS.length)]);
    }
    if (choice <= 3) {
      return INTERVAL_SPELLINGS[random.nextInt(INTERVAL_SPELLINGS.length)];
    }
    return new RowReferenceEvaluator.Interval(
        random.nextInt(7) - 3,
        random.nextInt(61) - 30,
        (random.nextInt(9) - 4) * 3_600_000_000L + random.nextInt(3) - 1);
  }

  private static final int[] INTERVAL_INTS = {
    Integer.MIN_VALUE, Integer.MIN_VALUE + 1, -1, 0, 1, Integer.MAX_VALUE - 1, Integer.MAX_VALUE
  };
  private static final long[] INTERVAL_LONGS = {
    Long.MIN_VALUE,
    Long.MIN_VALUE + 1,
    -86_400_000_000L,
    -1L,
    0L,
    1L,
    86_400_000_000L,
    Long.MAX_VALUE - 1,
    Long.MAX_VALUE
  };

  /** One month, one day and their negations, each in several spellings. */
  private static final RowReferenceEvaluator.Interval[] INTERVAL_SPELLINGS = {
    new RowReferenceEvaluator.Interval(1, 0, 0),
    new RowReferenceEvaluator.Interval(0, 30, 0),
    new RowReferenceEvaluator.Interval(0, 0, 720 * 3_600_000_000L),
    new RowReferenceEvaluator.Interval(0, 29, 86_400_000_000L),
    new RowReferenceEvaluator.Interval(0, 1, 0),
    new RowReferenceEvaluator.Interval(0, 0, 86_400_000_000L),
    new RowReferenceEvaluator.Interval(-1, 0, 0),
    new RowReferenceEvaluator.Interval(0, -30, 0),
    new RowReferenceEvaluator.Interval(0, 30, -1),
    new RowReferenceEvaluator.Interval(0, 29, 86_399_999_999L),
  };

  private static RowReferenceEvaluator.Timestamp timestampValue(Random random, LogicalTypeId type) {
    long sign = random.nextBoolean() ? 1 : -1;
    long value =
        switch (random.nextInt(24)) {
          case 0 -> Long.MIN_VALUE;
          case 1 -> Long.MAX_VALUE;
          case 2 -> sign * (Long.MAX_VALUE / 1_000_000L + 1);
          case 3 -> sign * (Long.MAX_VALUE / 1000L + 1);
          default ->
              (random.nextInt(9) - 4) * TIMESTAMP_SCALES[random.nextInt(TIMESTAMP_SCALES.length)]
                  + TIMESTAMP_REMAINDERS[random.nextInt(TIMESTAMP_REMAINDERS.length)];
        };
    return new RowReferenceEvaluator.Timestamp(type, value);
  }

  /** Magnitudes of a second, a day and a year in each unit, and one. */
  private static final long[] TIMESTAMP_SCALES = {
    1L, 1000L, 1_000_000L, 1_000_000_000L, 86_400L, 86_400_000_000L, 31_536_000_000_000L
  };

  /** Remainders below a millisecond, a microsecond and a second, of both signs, and none. */
  private static final long[] TIMESTAMP_REMAINDERS = {0L, 0L, 0L, 1L, -1L, 999L, -999L, 1001L};

  /**
   * A 128-bit value (change 123): an extreme now and then, a value at the carry between the words,
   * or a small value, so arithmetic both succeeds and overflows and carries cross the words.
   */
  private static RowReferenceEvaluator.Int wideValue(Random random, LogicalTypeId type) {
    boolean unsigned = type == LogicalTypeId.UINT128;
    BigInteger min = unsigned ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(127).negate();
    BigInteger max = BigInteger.ONE.shiftLeft(unsigned ? 128 : 127).subtract(BigInteger.ONE);
    BigInteger twoTo64 = BigInteger.ONE.shiftLeft(64);
    BigInteger value =
        switch (random.nextInt(16)) {
          case 0 -> min;
          case 1 -> max;
          case 2 -> twoTo64.subtract(BigInteger.ONE);
          case 3 -> twoTo64;
          case 4 -> unsigned ? twoTo64.add(BigInteger.TWO) : twoTo64.negate();
          case 5 -> max.shiftRight(1).add(BigInteger.ONE);
          // Change 135.17 (D5): one unit around 2^53 and 2^63, which DOUBLE cannot tell apart.
          case 6 -> {
            BigInteger near =
                BigInteger.ONE
                    .shiftLeft(random.nextBoolean() ? 53 : 63)
                    .add(BigInteger.valueOf(random.nextInt(3) - 1));
            yield !unsigned && random.nextBoolean() ? near.negate() : near;
          }
          default -> BigInteger.valueOf(unsigned ? random.nextInt(9) : random.nextInt(9) - 4);
        };
    return new RowReferenceEvaluator.Int(type, value);
  }

  /**
   * A decimal at its type's scale (change 123): the precision's extremes now and then, a value
   * ending in 5, which ties when the scale drops a digit, or a small value.
   */
  private static BigDecimal decimalValue(Random random, LogicalType type) {
    LogicalType.DecimalTypeInfo decimal = (LogicalType.DecimalTypeInfo) type.extraTypeInfo();
    BigInteger max = BigInteger.TEN.pow(decimal.precision()).subtract(BigInteger.ONE);
    BigInteger unscaled =
        switch (random.nextInt(16)) {
          case 0 -> max;
          case 1 -> max.negate();
          case 2 -> BigInteger.valueOf(random.nextBoolean() ? 5 : -5);
          case 3 -> BigInteger.valueOf(random.nextBoolean() ? 15 : -25).min(max).max(max.negate());
          case 4 -> max.divide(BigInteger.TWO);
          // Change 135.17 (D5): a small whole number of some decimal unit, so values at different
          // scales and integers are often equal.
          case 5 ->
              BigInteger.valueOf(random.nextInt(5) - 2)
                  .multiply(BigInteger.TEN.pow(random.nextInt(decimal.scale() + 1)))
                  .min(max)
                  .max(max.negate());
          default -> BigInteger.valueOf(random.nextInt(9) - 4);
        };
    return new BigDecimal(unscaled, decimal.scale());
  }

  private static ValueVector vectorOf(
      LogicalType logical,
      Object[] values,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope) {
    LogicalTypeId type = logical.id();
    if (type == LogicalTypeId.INT128
        || type == LogicalTypeId.UINT128
        || type == LogicalTypeId.DECIMAL) {
      return exactVector(logical, values, state, governor, scope);
    }
    if (type == LogicalTypeId.INTERVAL) {
      return intervalVector(values, state, governor, scope);
    }
    return switch (type) {
      case INT64 -> TestVectors.int64(state, governor, scope, cast(values, Long[]::new));
      case DATE -> {
        Integer[] days = new Integer[values.length];
        for (int i = 0; i < values.length; i++) {
          days[i] = values[i] == null ? null : ((RowReferenceEvaluator.Date) values[i]).days();
        }
        yield TestVectors.int32(state, governor, scope, days);
      }
      case TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ -> {
        Long[] raw = new Long[values.length];
        for (int i = 0; i < values.length; i++) {
          raw[i] = values[i] == null ? null : ((RowReferenceEvaluator.Timestamp) values[i]).value();
        }
        yield TestVectors.int64(state, governor, scope, raw);
      }
      case INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, SERIAL -> {
        Long[] bits = new Long[values.length];
        for (int i = 0; i < values.length; i++) {
          // The low 64 bits: a UINT64 value above the long range keeps its bit pattern.
          bits[i] =
              values[i] == null
                  ? null
                  : ((RowReferenceEvaluator.Int) values[i]).value().longValue();
        }
        yield TestVectors.integers(state, governor, scope, type.physicalType().width(), bits);
      }
      // Floating values are written as their raw bits through the fixed-width integer writer.
      case DOUBLE, FLOAT -> {
        Long[] bits = new Long[values.length];
        for (int i = 0; i < values.length; i++) {
          bits[i] =
              values[i] == null
                  ? null
                  : values[i] instanceof Double d
                      ? Double.doubleToRawLongBits(d)
                      : (long) Float.floatToRawIntBits((Float) values[i]);
        }
        yield TestVectors.integers(state, governor, scope, type.physicalType().width(), bits);
      }
      case BOOL -> TestVectors.bools(state, governor, scope, cast(values, Boolean[]::new));
      case STRING -> {
        byte[][] bytes = new byte[values.length][];
        for (int i = 0; i < values.length; i++) {
          bytes[i] = values[i] == null ? null : ((RowReferenceEvaluator.Str) values[i]).bytes();
        }
        yield TestVectors.utf8(state, governor, scope, bytes);
      }
      case INTERNAL_ID -> {
        long[] tables = new long[values.length];
        long[] offsets = new long[values.length];
        for (int i = 0; i < values.length; i++) {
          tables[i] = ((InternalId) values[i]).tableId();
          offsets[i] = ((InternalId) values[i]).offset();
        }
        yield TestVectors.ids(state, governor, scope, tables, offsets);
      }
      default -> throw new IllegalArgumentException(type.name());
    };
  }

  /** A vector of the 16 native bytes of each interval: months, days, then micros. */
  private static ValueVector intervalVector(
      Object[] values, DataChunkState state, MemoryGovernor governor, MemoryScope scope) {
    ValueVector vector =
        ValueVector.allocate(
            VectorLayout.forPhysicalType(PhysicalTypeId.INTERVAL),
            state.capacity(),
            state,
            governor,
            scope);
    for (int row = 0; row < values.length; row++) {
      if (values[row] instanceof RowReferenceEvaluator.Interval value) {
        vector.setInt128(
            row, (value.months() & 0xFFFFFFFFL) | ((long) value.days() << 32), value.micros());
      } else {
        vector.setNull(row);
      }
    }
    vector.setBaseAndCount(0, values.length);
    return vector;
  }

  /** A vector of 128-bit values or of decimals' scaled integers, in the physical width. */
  private static ValueVector exactVector(
      LogicalType type,
      Object[] values,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope) {
    ValueVector vector =
        ValueVector.allocate(
            VectorLayout.forPhysicalType(type.physicalType()),
            state.capacity(),
            state,
            governor,
            scope);
    for (int row = 0; row < values.length; row++) {
      Object value = values[row];
      if (value == null) {
        vector.setNull(row);
        continue;
      }
      BigInteger exact =
          value instanceof BigDecimal decimal
              ? decimal.unscaledValue()
              : ((RowReferenceEvaluator.Int) value).value();
      switch (type.physicalType().width()) {
        case 16 -> vector.setInt128(row, exact.longValue(), exact.shiftRight(64).longValue());
        case 8 -> vector.setLong(row, exact.longValue());
        case 4 -> vector.setInt(row, exact.intValue());
        default -> vector.setShort(row, exact.shortValue());
      }
    }
    vector.setBaseAndCount(0, values.length);
    return vector;
  }

  private static <T> T[] cast(Object[] values, IntFunction<T[]> factory) {
    T[] out = factory.apply(values.length);
    for (int i = 0; i < values.length; i++) {
      @SuppressWarnings("unchecked")
      T value = (T) values[i];
      out[i] = value;
    }
    return out;
  }
}
