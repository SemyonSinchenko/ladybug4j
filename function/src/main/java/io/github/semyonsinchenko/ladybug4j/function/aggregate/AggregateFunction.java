package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.function.kernel.AggregateDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.Int128Definitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import io.github.semyonsinchenko.ladybug4j.function.spi.AggregateDefinition;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * One aggregate of an aggregate operator: its kind, its argument's physical type, and where its
 * state columns sit in an entry's state. Native counterparts: {@code CountFunction}, {@code
 * CountStarFunction}, {@code SumFunction}, {@code AvgFunction}, and {@code MinMaxFunction} of
 * {@code src/include/function/aggregate}.
 *
 * <p>State columns, in the Arrow execution layout, one little-endian array per column within a
 * state area (see {@link AggregateEntries}):
 *
 * <ul>
 *   <li>{@code COUNT_STAR}, {@code COUNT}: {@code int64} count;
 *   <li>{@code SUM}: a 128-bit sum, signed {@code int128} over the signed types and unsigned {@code
 *       uint128} over the unsigned types, then a validity bitmap ("seen");
 *   <li>{@code AVG}: a 128-bit sum, then the {@code int64} count; null while the count is 0. The
 *       sum is a signed {@code int128} over the signed widths and an unsigned {@code uint128} over
 *       the unsigned widths, native's {@code AvgState<int128_t>} and {@code AvgState<uint128_t>};
 *       the result is their exact quotient rounded once ({@link ExactAverage});
 *   <li>{@code SUM} and {@code AVG} over {@code FLOAT} and {@code DOUBLE}: a Neumaier-compensated
 *       {@code double} sum, the sum word in the first eight bytes of the 128-bit sum column and the
 *       compensation word in the last eight. A value of multiplicity {@code m} is one term {@code
 *       value * m}, where native adds it {@code m} times in row order;
 *   <li>{@code MIN}, {@code MAX}: the value in the argument's layout (a bit-packed Boolean, a 1-,
 *       2-, 4-, 8- or 16-byte integer whose unsigned values keep their bit pattern, a {@code FLOAT}
 *       or {@code DOUBLE} with its exact bits, or a 16-byte Arrow {@code Utf8View} view whose
 *       out-of-line bytes live in the entry's {@link ByteStore}), then a validity bitmap;
 *   <li>{@code PLUGIN}: the plugin state's {@code long} bits ({@link PluginAggregate}), then a
 *       validity bitmap ("seen"); every value is passed once per unit of multiplicity.
 * </ul>
 *
 * <p>A bitmap column takes one byte per entry so that every column's width is a whole number of
 * bytes; its bits use the first eighth. Nulls are skipped. {@code COUNT_STAR}, {@code COUNT},
 * {@code SUM}, and {@code AVG} add a value {@code multiplicity} times; {@code MIN} and {@code MAX}
 * ignore multiplicity. {@code SUM} adds {@code value * multiplicity} as one checked 128-bit
 * multiply-add, which equals native's repeated adds whenever those succeed. Narrow signed values
 * are sign-extended and unsigned values zero-extended into the 128-bit sum.
 *
 * <p>A decimal argument runs the state of its physical integer type over its unscaled values;
 * {@link #decimalResult} gives a {@code SUM} its {@code 10^38} bound and an {@code AVG} its decimal
 * quotient ({@link ExactAverage#decimalLow}).
 *
 * <p>An unsigned sum adds every value through unsigned 128-bit arithmetic and fails with native's
 * {@code UINT128} message when it passes {@code 2^128 - 1}; a signed sum fails with the {@code
 * INT128} message. A 128-bit value times its multiplicity is checked before it is added.
 */
public final class AggregateFunction {

  /** The most fraction digits a decimal {@code AVG} adds to its argument's scale. */
  private static final int AVERAGE_EXTRA_DIGITS = 6;

  private final AggregateKind kind;
  private final PhysicalTypeId argument;
  private final int first;
  private final int second;
  private final int valueWidth;

  /** The value type {@code SUM}, {@code AVG}, {@code MIN} and {@code MAX} read; null otherwise. */
  private final KeyType valueType;

  /** A {@code COLLECT} element's stored width ({@link CollectLists#elementWidth}); 0 otherwise. */
  private final int collectWidth;

  /**
   * A nested {@code COLLECT}'s element group, the index of its {@link ElementStore} in every state
   * area ({@link AggregateEntries#defineElements}); -1 otherwise, and until {@link
   * #collectingInto}.
   */
  private final int elementGroup;

  /**
   * The internal-ID field of a {@code DISTINCT} nested {@code COLLECT}'s node or relationship
   * elements, whose repeats are dropped when the list is written; -1 otherwise.
   */
  private final int idField;

  /** A {@code PLUGIN} aggregate's definitions; null otherwise. */
  private final PluginAggregate plugin;

  /** A decimal {@code SUM} or {@code AVG}'s result scale ({@link #decimalResult}); -1 otherwise. */
  private final int decimalScale;

  /** A decimal {@code AVG}'s {@code 10^(result scale - argument scale)}; 0 otherwise. */
  private final long averageFactor;

  /**
   * A built-in aggregate.
   *
   * @param argument the argument's physical type, or {@code null} for {@code COUNT_STAR}
   * @param offset the state bytes of an entry before this aggregate's first column
   * @throws IllegalArgumentException for an argument type the kind does not implement, or for
   *     {@code PLUGIN}, which {@link #of} makes
   */
  public AggregateFunction(AggregateKind kind, PhysicalTypeId argument, int offset) {
    this(kind, argument, offset, null);
    if (kind == AggregateKind.PLUGIN) {
      throw new IllegalArgumentException("a plugin aggregate needs its definition");
    }
  }

  /**
   * The aggregate of the bound overload {@code overload}, built-in or plugin.
   *
   * @param argument the argument's physical type, or {@code null} for {@code COUNT_STAR}
   * @param offset the state bytes of an entry before this aggregate's first column
   * @throws IllegalArgumentException for an overload or argument type that is not implemented
   */
  public static AggregateFunction of(
      FunctionOverload overload, PhysicalTypeId argument, int offset) {
    AggregateKind kind = AggregateKind.of(overload);
    if (kind != AggregateKind.PLUGIN) {
      return new AggregateFunction(kind, argument, offset);
    }
    AggregateDefinition definition = (AggregateDefinition) overload.implementation();
    return new AggregateFunction(
        kind,
        argument,
        offset,
        new PluginAggregate(
            overload.name(),
            overload.parameterTypes().getFirst(),
            overload.returnType(),
            definition));
  }

  private AggregateFunction(
      AggregateKind kind, PhysicalTypeId argument, int offset, PluginAggregate plugin) {
    this(kind, argument, offset, plugin, -1, -1, -1, 0);
  }

  private AggregateFunction(
      AggregateKind kind,
      PhysicalTypeId argument,
      int offset,
      PluginAggregate plugin,
      int elementGroup,
      int idField,
      int decimalScale,
      long averageFactor) {
    this.plugin = plugin;
    this.decimalScale = decimalScale;
    this.averageFactor = averageFactor;
    this.kind = kind;
    this.argument = argument;
    this.valueWidth = valueWidth(kind, argument);
    this.valueType =
        kind == AggregateKind.COUNT_STAR
                || kind == AggregateKind.COUNT
                || collectsNested(kind, argument)
            ? null
            : valueType(kind, argument);
    this.collectWidth =
        kind != AggregateKind.COLLECT
            ? 0
            : valueType == null ? CollectLists.NESTED_WIDTH : CollectLists.elementWidth(valueType);
    this.first = offset;
    this.second = offset + valueWidth;
    this.elementGroup = elementGroup;
    this.idField = idField;
  }

  /**
   * This nested {@code COLLECT} storing its elements in element group {@code group}; with {@code
   * idField} at least 0 a {@code DISTINCT} collection of nodes or relationships whose internal ID
   * is that field.
   *
   * @throws IllegalStateException for any other aggregate
   */
  public AggregateFunction collectingInto(int group, int idField) {
    if (!collectsNested()) {
      throw new IllegalStateException(kind + " over " + argument + " stores no elements");
    }
    return new AggregateFunction(
        kind, argument, first, plugin, group, idField, decimalScale, averageFactor);
  }

  /**
   * This {@code SUM} or {@code AVG} over a decimal at scale {@code argumentScale}, whose result is
   * the decimal at scale {@code resultScale} ({@link AggregateKind#decimalResult}): the state stays
   * the signed sum of the unscaled values; a {@code SUM} result fails once its magnitude reaches
   * {@code 10^38}, and an {@code AVG} result is the decimal quotient rounded half away from zero.
   *
   * @throws IllegalStateException for another aggregate, or an unsigned or floating argument
   * @throws IllegalArgumentException when the scales do not fit the kind's rule
   */
  public AggregateFunction decimalResult(int argumentScale, int resultScale) {
    if ((kind != AggregateKind.SUM && kind != AggregateKind.AVG)
        || floatingSum()
        || unsignedSum()) {
      throw new IllegalStateException(kind + " over " + argument + " has no decimal result");
    }
    int extra = resultScale - argumentScale;
    boolean fits =
        kind == AggregateKind.SUM ? extra == 0 : extra >= 0 && extra <= AVERAGE_EXTRA_DIGITS;
    if (!fits || argumentScale < 0 || resultScale > Int128Math.MAX_POWER_OF_TEN) {
      throw new IllegalArgumentException(
          kind + " from scale " + argumentScale + " to scale " + resultScale);
    }
    return new AggregateFunction(
        kind,
        argument,
        first,
        plugin,
        elementGroup,
        idField,
        resultScale,
        kind == AggregateKind.AVG ? Int128Math.pow10Low(extra) : 0);
  }

  /**
   * The element group of a nested {@code COLLECT}.
   *
   * @throws IllegalStateException before {@link #collectingInto} gave it one
   */
  public int elementGroup() {
    if (elementGroup < 0) {
      throw new IllegalStateException("COLLECT over " + argument + " has no element group");
    }
    return elementGroup;
  }

  /** Whether this is a {@code COLLECT} over nested values, kept in an {@link ElementStore}. */
  public boolean collectsNested() {
    return collectsNested(kind, argument);
  }

  /** Whether {@code kind} over {@code argument} is a {@code COLLECT} over nested values. */
  public static boolean collectsNested(AggregateKind kind, PhysicalTypeId argument) {
    return kind == AggregateKind.COLLECT
        && (argument == PhysicalTypeId.STRUCT || argument == PhysicalTypeId.LIST);
  }

  /** The state bytes one entry of {@code kind} over {@code argument} takes. */
  public static int stateBytes(AggregateKind kind, PhysicalTypeId argument) {
    int value = valueWidth(kind, argument);
    return switch (kind) {
      case COUNT_STAR, COUNT -> value;
      case SUM -> value + 1;
      case AVG -> value + Long.BYTES;
      case MIN, MAX, PLUGIN -> value + 1;
      case COLLECT -> value + Long.BYTES;
    };
  }

  private static int valueWidth(AggregateKind kind, PhysicalTypeId argument) {
    return switch (kind) {
      case COUNT_STAR -> {
        if (argument != null) {
          throw new IllegalArgumentException("COUNT_STAR takes no argument: " + argument);
        }
        yield Long.BYTES;
      }
      case COUNT -> {
        if (argument == null) {
          throw new IllegalArgumentException("COUNT needs an argument");
        }
        yield Long.BYTES;
      }
      case SUM, AVG -> {
        valueType(kind, argument);
        yield 16;
      }
      case PLUGIN -> {
        valueType(kind, argument);
        yield Long.BYTES;
      }
      case COLLECT -> {
        if (!collectsNested(kind, argument)) {
          valueType(kind, argument);
        }
        yield 16;
      }
      case MIN, MAX ->
          switch (valueType(kind, argument)) {
            case BOOL, INT8, UINT8 -> 1;
            case INT16, UINT16 -> Short.BYTES;
            case INT32, UINT32 -> Integer.BYTES;
            case INT64, UINT64, DOUBLE -> Long.BYTES;
            case FLOAT -> Float.BYTES;
            case INT128, UINT128, INTERVAL, STRING -> 16;
            case INTERNAL_ID -> throw new IllegalStateException("not a value type");
          };
    };
  }

  /**
   * The value type {@code kind} reads: every integer width for {@code AVG}, the signed widths for
   * {@code SUM} (an unsigned sum is a {@code UINT128}, which is no query type), {@code FLOAT} and
   * {@code DOUBLE} for all four, and additionally {@code BOOL}, {@code STRING} and {@code INTERVAL}
   * for {@code MIN} and {@code MAX}. Every other argument fails with the diagnostic the mapper has
   * always reported.
   */
  private static KeyType valueType(AggregateKind kind, PhysicalTypeId argument) {
    if (argument == null) {
      throw new IllegalArgumentException(kind + " needs an argument");
    }
    KeyType type = KeyType.ofOrNull(argument);
    boolean implemented =
        type != null
            && switch (type) {
              case INT8, INT16, INT32, INT64 -> true;
              case UINT8, UINT16, UINT32, UINT64, INT128, UINT128 -> true;
              case BOOL, STRING, INTERVAL ->
                  kind == AggregateKind.MIN
                      || kind == AggregateKind.MAX
                      || kind == AggregateKind.COLLECT;
              case FLOAT, DOUBLE -> true;
              case INTERNAL_ID -> false;
            };
    if (!implemented) {
      throw new IllegalArgumentException(kind + " over " + argument + " is not implemented");
    }
    return type;
  }

  public AggregateKind kind() {
    return kind;
  }

  /** The argument's physical type, or {@code null} for {@code COUNT_STAR}. */
  public PhysicalTypeId argument() {
    return argument;
  }

  /** The state bytes of one entry. */
  public int stateBytes() {
    return stateBytes(kind, argument);
  }

  /**
   * The byte offset, within an entry's state area of {@code capacity} rows, at which this
   * aggregate's state column {@code column} (0 or 1) starts.
   */
  public long columnStart(long capacity, int column) {
    return capacity * (column == 0 ? first : second);
  }

  /**
   * The state bytes of an entry before this aggregate's state column {@code column} (0 or 1): the
   * column starts at {@code capacity * stateOffset(column)} of an area of {@code capacity} rows.
   */
  public int stateOffset(int column) {
    return column == 0 ? first : second;
  }

  /** The value type {@code SUM}, {@code AVG}, {@code MIN} and {@code MAX} read; null otherwise. */
  public KeyType valueType() {
    return valueType;
  }

  /** The width in bytes of one entry of state column {@code column}; a bitmap column takes 1. */
  public int columnWidth(int column) {
    if (column == 0) {
      return valueWidth;
    }
    return switch (kind) {
      case COUNT_STAR, COUNT -> throw new IllegalArgumentException(kind + " has one state column");
      case SUM, MIN, MAX, PLUGIN -> 1;
      case AVG, COLLECT -> Long.BYTES;
    };
  }

  // ---------------------------------------------------------------------------------------------
  // Updates.

  /**
   * Adds argument row {@code positions[i]} to entry {@code i}, for {@code i < count}; {@code
   * argument} is {@code null} for {@code COUNT_STAR}. Native {@code updatePos}.
   *
   * @throws AggregateOverflowException when a count or a sum leaves its range
   */
  public void updateEach(
      AggregateEntries entries,
      int count,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    requireMultiplicity(multiplicity);
    if (count == 0) {
      return;
    }
    // One entry, as an ungrouped aggregate updates once per batch: one count, no grouping.
    if (count == 1 && kind == AggregateKind.COUNT_STAR) {
      addCount(entries, 0, first, multiplicity);
      return;
    }
    if (count == 1 && kind == AggregateKind.COUNT) {
      if (argument.isValid(positions[0])) {
        addCount(entries, 0, first, multiplicity);
      }
      return;
    }
    if (kind == AggregateKind.MIN || kind == AggregateKind.MAX) {
      offerEach(entries, count, argument, positions);
      return;
    }
    if (kind == AggregateKind.COLLECT && valueType == null) {
      CollectLists.appendNestedEach(
          entries, count, argument, positions, multiplicity, elementGroup(), first, second);
      return;
    }
    if (kind == AggregateKind.COLLECT) {
      CollectLists.appendEach(
          entries,
          count,
          argument,
          positions,
          multiplicity,
          valueType,
          collectWidth,
          first,
          second);
      return;
    }
    if (kind == AggregateKind.PLUGIN) {
      for (int i = 0; i < count; i++) {
        if (argument.isValid(positions[i])) {
          addPlugin(entries, i, plugin.read(argument, positions[i]), multiplicity);
        }
      }
      return;
    }
    updateByArea(entries, count, argument, positions, multiplicity);
  }

  /** {@code COUNT}, {@code COUNT_STAR}, {@code SUM} and {@code AVG} per state area. */
  private void updateByArea(
      AggregateEntries entries,
      int count,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    int areas = entries.groupByArea(count);
    int from = 0;
    for (int area = 0; area < areas; area++) {
      int to = entries.areaEnds[area];
      switch (kind) {
        case COUNT_STAR -> countStarsInArea(entries, area, from, to, multiplicity);
        case COUNT ->
            countValidInArea(entries, area, from, to, argument, positions, multiplicity, first);
        case SUM, AVG -> sumEachInArea(entries, area, from, to, argument, positions, multiplicity);
        case MIN, MAX -> throw new IllegalStateException("MIN and MAX offer per area");
        case COLLECT -> throw new IllegalStateException("COLLECT appends per entry");
        case PLUGIN -> throw new IllegalStateException("a plugin aggregate updates per entry");
      }
      from = to;
    }
  }

  /**
   * Counts every entry {@code byArea[from, to)} of slot {@code area} {@code multiplicity} times.
   */
  private void countStarsInArea(
      AggregateEntries entries, int area, int from, int to, long multiplicity) {
    MemorySegment region = entries.regions[area];
    long counts = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    for (int k = from; k < to; k++) {
      addCountAt(region, counts + (rows[byArea[k]] << 3), multiplicity);
    }
  }

  /**
   * Counts the entries {@code byArea[from, to)} of slot {@code area} whose argument is valid {@code
   * multiplicity} times, in the {@code int64} count column {@code prefix} state bytes into an
   * entry: a {@code COUNT}'s count, or an {@code AVG}'s.
   */
  private static void countValidInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity,
      int prefix) {
    MemorySegment region = entries.regions[area];
    long counts = entries.bases[area] + entries.capacities[area] * prefix;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      addCountAt(region, counts + (rows[i] << 3), multiplicity);
    }
  }

  /**
   * Adds each valid argument row of the entries {@code byArea[from, to)} of {@link
   * AggregateEntries#groupByArea}, which all live in slot {@code area}'s state area, to its entry:
   * the area's segment and column starts are locals and the argument is read through local copies
   * of its segments, so the per-row loop reads no slot and no view field. An entry's rows keep
   * their order, so a floating sum adds in processing order. The sums of an area are added first,
   * then a second pass marks its entries seen or counts them; entries are updated area by area, so
   * when several entries of one batch overflow, the one reported is the first in that order.
   */
  private void sumEachInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    // One small method per type, as for the per-area offers.
    switch (valueType) {
      case INT8 -> sumInt8sInArea(entries, area, from, to, argument, positions, multiplicity);
      case INT16 -> sumInt16sInArea(entries, area, from, to, argument, positions, multiplicity);
      case INT32 -> sumInt32sInArea(entries, area, from, to, argument, positions, multiplicity);
      case INT64 -> sumInt64sInArea(entries, area, from, to, argument, positions, multiplicity);
      case UINT8 -> sumUInt8sInArea(entries, area, from, to, argument, positions, multiplicity);
      case UINT16 -> sumUInt16sInArea(entries, area, from, to, argument, positions, multiplicity);
      case UINT32 -> sumUInt32sInArea(entries, area, from, to, argument, positions, multiplicity);
      case UINT64 -> sumUInt64sInArea(entries, area, from, to, argument, positions, multiplicity);
      case FLOAT -> sumFloatsInArea(entries, area, from, to, argument, positions, multiplicity);
      case DOUBLE -> sumDoublesInArea(entries, area, from, to, argument, positions, multiplicity);
      case INT128, UINT128 ->
          sum128sInArea(entries, area, from, to, argument, positions, multiplicity);
      case BOOL, STRING, INTERNAL_ID, INTERVAL ->
          throw new IllegalStateException(kind + " over " + valueType);
    }
    // A floating or 128-bit value with multiplicity 0 is not added, as the single-row update skips
    // it; an integer one adds zero and still counts. A second pass keeps each sum loop small.
    boolean skipped =
        multiplicity == 0
            && (valueType == KeyType.FLOAT
                || valueType == KeyType.DOUBLE
                || valueType == KeyType.INT128
                || valueType == KeyType.UINT128);
    if (skipped) {
      return;
    }
    if (kind == AggregateKind.AVG) {
      countValidInArea(entries, area, from, to, argument, positions, multiplicity, second);
    } else {
      markValidSeenInArea(entries, area, from, to, argument, positions);
    }
  }

  /** Marks the entries {@code byArea[from, to)} of slot {@code area} with a valid argument seen. */
  private void markValidSeenInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long seen = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      if (nullable && !Validity.isValid(validity, base + positions[i])) {
        continue;
      }
      markSeenAt(region, seen, rows[i]);
    }
  }

  private void sumInt8sInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = data.get(ValueLayout.JAVA_BYTE, row);
      long entry = rows[i];
      addSignedAt(region, sums + (entry << 4), value, multiplicity);
    }
  }

  private void sumInt16sInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = data.get(NativeLayouts.LE_SHORT, row << 1);
      long entry = rows[i];
      addSignedAt(region, sums + (entry << 4), value, multiplicity);
    }
  }

  private void sumInt32sInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = data.get(NativeLayouts.LE_INT, row << 2);
      long entry = rows[i];
      addSignedAt(region, sums + (entry << 4), value, multiplicity);
    }
  }

  private void sumInt64sInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = data.get(NativeLayouts.LE_LONG, row << 3);
      long entry = rows[i];
      addSignedAt(region, sums + (entry << 4), value, multiplicity);
    }
  }

  private void sumUInt8sInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = Byte.toUnsignedLong(data.get(ValueLayout.JAVA_BYTE, row));
      long entry = rows[i];
      addUnsignedAt(region, sums + (entry << 4), value, multiplicity);
    }
  }

  private void sumUInt16sInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = Short.toUnsignedLong(data.get(NativeLayouts.LE_SHORT, row << 1));
      long entry = rows[i];
      addUnsignedAt(region, sums + (entry << 4), value, multiplicity);
    }
  }

  private void sumUInt32sInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = Integer.toUnsignedLong(data.get(NativeLayouts.LE_INT, row << 2));
      long entry = rows[i];
      addUnsignedAt(region, sums + (entry << 4), value, multiplicity);
    }
  }

  private void sumUInt64sInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = data.get(NativeLayouts.LE_LONG, row << 3);
      long entry = rows[i];
      addUnsignedAt(region, sums + (entry << 4), value, multiplicity);
    }
  }

  private void sumFloatsInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    if (multiplicity == 0) {
      return;
    }
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      double value = data.get(NativeLayouts.LE_FLOAT, row << 2);
      long entry = rows[i];
      addCompensatedAt(region, sums + (entry << 4), value * multiplicity);
    }
  }

  private void sumDoublesInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    if (multiplicity == 0) {
      return;
    }
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      double value = data.get(NativeLayouts.LE_DOUBLE, row << 3);
      long entry = rows[i];
      addCompensatedAt(region, sums + (entry << 4), value * multiplicity);
    }
  }

  private void sum128sInArea(
      AggregateEntries entries,
      int area,
      int from,
      int to,
      VectorView argument,
      int[] positions,
      long multiplicity) {
    if (multiplicity == 0) {
      return;
    }
    MemorySegment region = entries.regions[area];
    long sums = entries.bases[area] + entries.capacities[area] * first;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean unsigned = valueType == KeyType.UINT128;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long low = data.get(NativeLayouts.LE_LONG, row << 4);
      long high = data.get(NativeLayouts.LE_LONG, (row << 4) + 8);
      long entry = rows[i];
      long at = sums + (entry << 4);
      if (unsigned) {
        addUInt128At(region, at, low, high, multiplicity);
      } else {
        addInt128At(region, at, low, high, multiplicity);
      }
    }
  }

  /**
   * Adds the floating {@code value} times {@code multiplicity} to the entry's compensated {@code
   * double} sum as one term, and counts it.
   */
  private void addFloating(AggregateEntries entries, int index, double value, long multiplicity) {
    if (multiplicity == 0) {
      return;
    }
    addSum(entries, index, value * multiplicity);
    if (kind == AggregateKind.SUM) {
      markSeen(entries, index, second);
    } else {
      addCount(entries, index, second, multiplicity);
    }
  }

  /** Adds the signed {@code value} times {@code multiplicity} to the entry's sum and count. */
  private void addWeighted(AggregateEntries entries, int index, long value, long multiplicity) {
    addSignedAt(entries.region(index), sumAt(entries, index), value, multiplicity);
    if (kind == AggregateKind.SUM) {
      markSeen(entries, index, second);
    } else {
      addCount(entries, index, second, multiplicity);
    }
  }

  /** Adds the unsigned {@code value} times {@code multiplicity} to the entry's sum and count. */
  private void addWeightedUnsigned(
      AggregateEntries entries, int index, long value, long multiplicity) {
    addUnsignedAt(entries.region(index), sumAt(entries, index), value, multiplicity);
    seen(entries, index, multiplicity);
  }

  /**
   * Adds the 128-bit {@code (high, low)} times {@code multiplicity} to the entry's sum and count;
   * the product is checked first.
   *
   * @throws AggregateOverflowException with native's message when the product or the sum leaves the
   *     range
   */
  private void addWeighted128(
      AggregateEntries entries,
      int index,
      long low,
      long high,
      long multiplicity,
      boolean unsigned) {
    if (multiplicity == 0) {
      return;
    }
    if (unsigned) {
      addUInt128At(entries.region(index), sumAt(entries, index), low, high, multiplicity);
    } else {
      addInt128At(entries.region(index), sumAt(entries, index), low, high, multiplicity);
    }
    seen(entries, index, multiplicity);
  }

  /** Marks a {@code SUM} seen, or counts {@code multiplicity} rows of an {@code AVG}. */
  private void seen(AggregateEntries entries, int index, long multiplicity) {
    if (kind == AggregateKind.SUM) {
      markSeen(entries, index, second);
    } else {
      addCount(entries, index, second, multiplicity);
    }
  }

  /**
   * Adds every selected argument row, {@code positions[0..count)} of {@code selection}, to entry
   * {@code index}; {@code argument} is {@code null} for {@code COUNT_STAR}. Native {@code
   * updateAll}.
   *
   * @throws AggregateOverflowException when a count or a sum leaves its range
   */
  public void updateAll(
      AggregateEntries entries,
      int index,
      ValueVector argument,
      SelectionVector selection,
      int[] positions,
      int count,
      long multiplicity) {
    requireMultiplicity(multiplicity);
    switch (kind) {
      case COUNT_STAR -> addCount(entries, index, first, countInput(selection, null, multiplicity));
      case COUNT -> addCount(entries, index, first, countInput(selection, argument, multiplicity));
      case SUM, AVG -> sumAll(entries, index, argument.view(), positions, count, multiplicity);
      case MIN, MAX -> offerAll(entries, index, argument.view(), positions, count);
      case COLLECT -> {
        if (valueType == null) {
          CollectLists.appendNestedAll(
              entries,
              index,
              argument.view(),
              positions,
              count,
              multiplicity,
              elementGroup(),
              first,
              second);
        } else {
          CollectLists.appendAll(
              entries,
              index,
              argument.view(),
              positions,
              count,
              multiplicity,
              valueType,
              collectWidth,
              first,
              second);
        }
      }
      case PLUGIN -> {
        VectorView view = argument.view();
        for (int i = 0; i < count; i++) {
          if (view.isValid(positions[i])) {
            addPlugin(entries, index, plugin.read(view, positions[i]), multiplicity);
          }
        }
      }
    }
  }

  /** Updates a plugin entry's state with {@code value} {@code multiplicity} times. */
  private void addPlugin(AggregateEntries entries, int index, long value, long multiplicity) {
    if (multiplicity == 0) {
      return;
    }
    long state = bit(entries, index, second) ? readLong(entries, index, first) : plugin.initial();
    writeLong(entries, index, first, plugin.update(state, value, multiplicity));
    setBit(entries, index, second);
  }

  /**
   * Sums the selected valid rows in one batch total, then adds it times {@code multiplicity} to
   * entry {@code index}. A narrow width's batch total fits a {@code long}: at most 2^31 values
   * below 2^32 in magnitude. The 8-byte widths keep a 128-bit total, far inside its range.
   */
  private void sumAll(
      AggregateEntries entries,
      int index,
      VectorView view,
      int[] positions,
      int count,
      long multiplicity) {
    boolean nullable = view.mayHaveNulls();
    if (valueType == KeyType.FLOAT || valueType == KeyType.DOUBLE) {
      sumFloating(entries, index, view, positions, count, multiplicity);
      return;
    }
    MemorySegment validity = nullable ? view.validity() : null;
    MemorySegment data = view.data();
    long base = view.base();
    long total = 0;
    long valid = 0;
    switch (valueType) {
      case INT8 -> {
        for (int i = 0; i < count; i++) {
          long row = base + positions[i];
          if (!nullable || Validity.isValid(validity, row)) {
            total += data.get(ValueLayout.JAVA_BYTE, row);
            valid++;
          }
        }
      }
      case INT16 -> {
        for (int i = 0; i < count; i++) {
          long row = base + positions[i];
          if (!nullable || Validity.isValid(validity, row)) {
            total += data.get(NativeLayouts.LE_SHORT, row << 1);
            valid++;
          }
        }
      }
      case INT32 -> {
        for (int i = 0; i < count; i++) {
          long row = base + positions[i];
          if (!nullable || Validity.isValid(validity, row)) {
            total += data.get(NativeLayouts.LE_INT, row << 2);
            valid++;
          }
        }
      }
      case UINT8 -> {
        for (int i = 0; i < count; i++) {
          long row = base + positions[i];
          if (!nullable || Validity.isValid(validity, row)) {
            total += Byte.toUnsignedLong(data.get(ValueLayout.JAVA_BYTE, row));
            valid++;
          }
        }
      }
      case UINT16 -> {
        for (int i = 0; i < count; i++) {
          long row = base + positions[i];
          if (!nullable || Validity.isValid(validity, row)) {
            total += Short.toUnsignedLong(data.get(NativeLayouts.LE_SHORT, row << 1));
            valid++;
          }
        }
      }
      case UINT32 -> {
        for (int i = 0; i < count; i++) {
          long row = base + positions[i];
          if (!nullable || Validity.isValid(validity, row)) {
            total += Integer.toUnsignedLong(data.get(NativeLayouts.LE_INT, row << 2));
            valid++;
          }
        }
      }
      // A 128-bit value is added row by row, so overflow is checked in native's order.
      case INT128, UINT128 -> {
        boolean unsigned = valueType == KeyType.UINT128;
        for (int i = 0; i < count; i++) {
          long row = base + positions[i];
          if (!nullable || Validity.isValid(validity, row)) {
            addWeighted128(
                entries,
                index,
                data.get(NativeLayouts.LE_LONG, row << 4),
                data.get(NativeLayouts.LE_LONG, (row << 4) + 8),
                multiplicity,
                unsigned);
          }
        }
        return;
      }
      case INT64 -> {
        long high = 0;
        for (int i = 0; i < count; i++) {
          long row = base + positions[i];
          if (!nullable || Validity.isValid(validity, row)) {
            long value = data.get(NativeLayouts.LE_LONG, row << 3);
            long next = total + value;
            high += (value >> 63) + (Long.compareUnsigned(next, total) < 0 ? 1 : 0);
            total = next;
            valid++;
          }
        }
        addBatch(entries, index, total, high, valid, multiplicity);
        return;
      }
      case UINT64 -> {
        long high = 0;
        for (int i = 0; i < count; i++) {
          long row = base + positions[i];
          if (!nullable || Validity.isValid(validity, row)) {
            long next = total + data.get(NativeLayouts.LE_LONG, row << 3);
            high += Long.compareUnsigned(next, total) < 0 ? 1 : 0;
            total = next;
            valid++;
          }
        }
        addBatchUnsigned(entries, index, total, high, valid, multiplicity);
        return;
      }
      case BOOL, FLOAT, DOUBLE, STRING, INTERNAL_ID, INTERVAL ->
          throw new IllegalStateException(kind + " over " + valueType);
    }
    // A narrow batch total is non-negative for the unsigned widths, whose sum is unsigned.
    if (unsignedSum()) {
      addBatchUnsigned(entries, index, total, 0, valid, multiplicity);
    } else {
      addBatch(entries, index, total, total >> 63, valid, multiplicity);
    }
  }

  /**
   * Native adds floating values row by row, and a batch total would round differently, so the
   * entry's sum is read once into a local, every row is added to it in row order exactly as {@link
   * #addFloating} adds it, and the sum and the count are written once.
   */
  private void sumFloating(
      AggregateEntries entries,
      int index,
      VectorView view,
      int[] positions,
      int count,
      long multiplicity) {
    if (multiplicity == 0) {
      return;
    }
    boolean nullable = view.mayHaveNulls();
    MemorySegment validity = nullable ? view.validity() : null;
    MemorySegment data = view.data();
    long base = view.base();
    boolean isFloat = valueType == KeyType.FLOAT;
    MemorySegment region = entries.region(index);
    long at = column(entries, index, first) + (entries.rows[index] << 4);
    long valid = 0;
    for (int i = 0; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      double value =
          isFloat
              ? data.get(NativeLayouts.LE_FLOAT, row << 2)
              : data.get(NativeLayouts.LE_DOUBLE, row << 3);
      addCompensatedAt(region, at, value * multiplicity);
      valid++;
    }
    if (valid == 0) {
      return;
    }
    if (kind == AggregateKind.SUM) {
      markSeen(entries, index, second);
    } else {
      addCount(entries, index, second, timesValid(valid, multiplicity));
    }
  }

  /** Adds a signed 128-bit batch total of {@code valid} rows times {@code multiplicity}. */
  private void addBatch(
      AggregateEntries entries, int index, long low, long high, long valid, long multiplicity) {
    if (valid == 0) {
      return;
    }
    addInt128At(entries.region(index), sumAt(entries, index), low, high, multiplicity);
    if (kind == AggregateKind.SUM) {
      setBit(entries, index, second);
    } else {
      addCount(entries, index, second, timesValid(valid, multiplicity));
    }
  }

  /**
   * Adds an unsigned 128-bit batch total of {@code valid} rows times {@code multiplicity}. The
   * rows' count is checked first; once it is below 2^63 the product of a batch total below 2^64 per
   * row is below 2^127.
   */
  private void addBatchUnsigned(
      AggregateEntries entries, int index, long low, long high, long valid, long multiplicity) {
    if (valid == 0) {
      return;
    }
    long rows = timesValid(valid, multiplicity);
    addUInt128At(entries.region(index), sumAt(entries, index), low, high, multiplicity);
    if (kind == AggregateKind.SUM) {
      setBit(entries, index, second);
    } else {
      addCount(entries, index, second, rows);
    }
  }

  private static long countInput(
      SelectionVector selection, ValueVector argument, long multiplicity) {
    try {
      return argument == null
          ? CountInputs.countStar(selection, multiplicity)
          : CountInputs.countValid(argument, selection, multiplicity);
    } catch (ArithmeticException overflow) {
      throw new AggregateOverflowException(overflow.getMessage());
    }
  }

  private static long timesValid(long valid, long multiplicity) {
    if (AggregateDefinitions.multiplyCountOverflows(valid, multiplicity)) {
      throw new AggregateOverflowException(
          "count overflow: " + valid + " rows times multiplicity " + multiplicity);
    }
    return AggregateDefinitions.multiplyCount(valid, multiplicity);
  }

  private static void requireMultiplicity(long multiplicity) {
    if (multiplicity < 0) {
      throw new IllegalArgumentException("negative multiplicity " + multiplicity);
    }
  }

  /**
   * Adds one non-null argument value with multiplicity 1, as a {@code DISTINCT} aggregate does for
   * each distinct value. A {@code BOOL} is 0 or 1. An integer is read from the low bits of its
   * width, so a caller may pass a narrow value sign- or zero-extended: an unsigned width's bits are
   * reinterpreted as unsigned here, and a {@code UINT64} is its bit pattern. A {@code DOUBLE} is
   * its raw bits and a {@code FLOAT} its raw bits in the low 32. {@code COUNT} ignores the value,
   * so any argument type counts.
   *
   * @throws AggregateOverflowException when a count or a sum leaves its range
   */
  public void addValue(AggregateEntries entries, int index, long value) {
    switch (kind) {
      case COUNT_STAR -> throw new IllegalStateException("COUNT_STAR has no distinct form");
      case COUNT -> addCount(entries, index, first, 1);
      case SUM, AVG -> {
        if (valueType == KeyType.DOUBLE) {
          addFloating(entries, index, Double.longBitsToDouble(value), 1);
        } else if (valueType == KeyType.FLOAT) {
          addFloating(entries, index, Float.intBitsToFloat((int) value), 1);
        } else if (unsignedSum()) {
          addWeightedUnsigned(
              entries, index, valueType == KeyType.UINT64 ? value : extended(value), 1);
        } else {
          addWeighted(entries, index, extended(value), 1);
        }
      }
      case MIN, MAX -> {
        switch (valueType) {
          case BOOL -> offerBool(entries, index, value != 0);
          case INT8 -> offerInt8(entries, index, (byte) value);
          case INT16 -> offerInt16(entries, index, (short) value);
          case INT32 -> offerInt32(entries, index, (int) value);
          case INT64 -> offerInt64(entries, index, value);
          case UINT8 -> offerUInt8(entries, index, (byte) value);
          case UINT16 -> offerUInt16(entries, index, (short) value);
          case UINT32 -> offerUInt32(entries, index, (int) value);
          case UINT64 -> offerUInt64(entries, index, value);
          case FLOAT -> offerFloat(entries, index, Float.intBitsToFloat((int) value));
          case DOUBLE -> offerDouble(entries, index, Double.longBitsToDouble(value));
          case STRING -> throw new IllegalStateException("a STRING value is added with addString");
          case INT128, UINT128, INTERVAL ->
              throw new IllegalStateException("a 128-bit value is added with addInt128");
          case INTERNAL_ID -> throw new IllegalStateException(kind + " over " + valueType);
        }
      }
      case PLUGIN -> addPlugin(entries, index, value, 1);
      case COLLECT ->
          CollectLists.appendFixed(entries, index, value, 0, collectWidth, first, second);
    }
  }

  /**
   * Adds one non-null 128-bit argument value with multiplicity 1, as {@link #addValue} does for the
   * narrower types.
   *
   * @throws AggregateOverflowException when a count or a sum leaves its range
   */
  public void addInt128(AggregateEntries entries, int index, long low, long high) {
    switch (kind) {
      case COUNT_STAR -> throw new IllegalStateException("COUNT_STAR has no distinct form");
      case COUNT -> addCount(entries, index, first, 1);
      case SUM, AVG -> addWeighted128(entries, index, low, high, 1, valueType == KeyType.UINT128);
      case MIN, MAX -> {
        if (valueType == KeyType.INTERVAL) {
          offerInterval(entries, index, low, high);
        } else {
          offerInt128(entries, index, low, high);
        }
      }
      case PLUGIN -> throw new IllegalStateException("a plugin aggregate takes no 128-bit value");
      case COLLECT ->
          CollectLists.appendFixed(entries, index, low, high, collectWidth, first, second);
    }
  }

  /**
   * The value of an integer below 2^63 held in the low bits of {@code value}, as a {@code long}.
   */
  private long extended(long value) {
    return switch (valueType) {
      case INT8 -> (byte) value;
      case INT16 -> (short) value;
      case INT32 -> (int) value;
      case INT64 -> value;
      case UINT8 -> value & 0xFFL;
      case UINT16 -> value & 0xFFFFL;
      case UINT32 -> value & 0xFFFF_FFFFL;
      case BOOL, UINT64, INT128, UINT128, INTERVAL, FLOAT, DOUBLE, STRING, INTERNAL_ID ->
          throw new IllegalStateException(kind + " over " + valueType);
    };
  }

  /**
   * Adds one non-null {@code STRING} argument of {@code length} bytes of {@code data} at {@code
   * start} with multiplicity 1; see {@link #addValue}.
   */
  public void addString(
      AggregateEntries entries, int index, MemorySegment data, long start, int length) {
    switch (kind) {
      case COUNT -> addCount(entries, index, first, 1);
      case MIN, MAX -> offerBytes(entries, index, data, start, length);
      case COLLECT -> CollectLists.appendString(entries, index, data, start, length, first, second);
      case COUNT_STAR, SUM, AVG, PLUGIN ->
          throw new IllegalStateException(kind + " takes no STRING argument");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Combine.

  /**
   * Merges entry {@code from}'s state of {@code source} into entry {@code to}'s state of {@code
   * target}, in place. Native {@code combine}. A string value that wins is copied into the target
   * entry's store.
   *
   * @throws AggregateOverflowException when a count or a sum leaves its range
   */
  public void combine(AggregateEntries target, int to, AggregateEntries source, int from) {
    switch (kind) {
      case COUNT_STAR, COUNT -> addCount(target, to, first, readLong(source, from, first));
      case SUM -> {
        if (!bit(source, from, second)) {
          return;
        }
        if (floatingSum()) {
          addSum(target, to, readInt128Double(source, from, 0));
          addSum(target, to, readInt128Double(source, from, 8));
        } else if (unsignedSum()) {
          addUInt128At(
              target.region(to),
              sumAt(target, to),
              readInt128(source, from, first, 0),
              readInt128(source, from, first, 8),
              1);
        } else {
          addInt128At(
              target.region(to),
              sumAt(target, to),
              readInt128(source, from, first, 0),
              readInt128(source, from, first, 8),
              1);
        }
        setBit(target, to, second);
      }
      case AVG -> {
        long count = readLong(source, from, second);
        if (count == 0) {
          return;
        }
        if (floatingSum()) {
          addSum(target, to, readInt128Double(source, from, 0));
          addSum(target, to, readInt128Double(source, from, 8));
          addCount(target, to, second, count);
          return;
        }
        long low = readInt128(source, from, first, 0);
        long high = readInt128(source, from, first, 8);
        if (unsignedSum()) {
          addUInt128At(target.region(to), sumAt(target, to), low, high, 1);
        } else {
          addInt128At(target.region(to), sumAt(target, to), low, high, 1);
        }
        addCount(target, to, second, count);
      }
      case MIN, MAX -> {
        if (bit(source, from, second)) {
          offerStored(target, to, source, from);
        }
      }
      case COLLECT -> {
        if (valueType == null) {
          CollectLists.combineNested(target, to, source, from, elementGroup(), first, second);
        } else {
          CollectLists.combine(target, to, source, from, collectWidth, first, second);
        }
      }
      case PLUGIN -> {
        if (bit(source, from, second)) {
          long state = readLong(source, from, first);
          if (bit(target, to, second)) {
            state = plugin.combine(readLong(target, to, first), state);
          }
          writeLong(target, to, first, state);
          setBit(target, to, second);
        }
      }
    }
  }

  /** Whether the sum is native's {@code double} sum: a {@code SUM} or {@code AVG} over floats. */
  private boolean floatingSum() {
    return valueType == KeyType.FLOAT || valueType == KeyType.DOUBLE;
  }

  /** Whether the 128-bit sum is unsigned: a {@code SUM} or {@code AVG} over an unsigned type. */
  private boolean unsignedSum() {
    return switch (valueType) {
      case UINT8, UINT16, UINT32, UINT64, UINT128 -> true;
      case BOOL, INT8, INT16, INT32, INT64, INT128, INTERVAL, FLOAT, DOUBLE, STRING, INTERNAL_ID ->
          false;
    };
  }

  // ---------------------------------------------------------------------------------------------
  // Results.

  /** Whether entry {@code index}'s result is null. */
  public boolean isNull(AggregateEntries entries, int index) {
    return switch (kind) {
      case COUNT_STAR, COUNT, COLLECT -> false;
      case AVG -> readLong(entries, index, second) == 0;
      case SUM, MIN, MAX, PLUGIN -> !bit(entries, index, second);
    };
  }

  /**
   * Writes entry {@code index}'s finalized result to {@code out} row {@code row}, or marks it null;
   * an integer {@code AVG} finalizes through {@link ExactAverage}. A {@code STRING} result is
   * written by the caller through {@link #stringLength} and {@link #copyString}.
   */
  public void write(AggregateEntries entries, int index, VectorView out, int row) {
    if (isNull(entries, index)) {
      out.setNull(row);
      return;
    }
    out.setValid(row);
    switch (kind) {
      case COUNT_STAR, COUNT -> out.setLong(row, readLong(entries, index, first));
      case SUM -> {
        if (floatingSum()) {
          out.setDouble(row, readSum(entries, index));
          return;
        }
        long low = readInt128(entries, index, first, 0);
        long high = readInt128(entries, index, first, 8);
        if (decimalScale >= 0
            && !Int128Math.magnitudeBelow(low, high, DECIMAL_LIMIT_LOW, DECIMAL_LIMIT_HIGH)) {
          throw decimalSumOverflow(decimalScale);
        }
        out.setInt128(row, low, high);
      }
      case AVG -> {
        if (floatingSum()) {
          out.setDouble(row, readSum(entries, index) / (double) readLong(entries, index, second));
          return;
        }
        long low = readInt128(entries, index, first, 0);
        long high = readInt128(entries, index, first, 8);
        long count = readLong(entries, index, second);
        if (decimalScale >= 0) {
          out.setInt128(
              row,
              ExactAverage.decimalLow(low, high, count, averageFactor),
              ExactAverage.decimalHigh(low, high, count, averageFactor));
          return;
        }
        out.setDouble(
            row,
            unsignedSum()
                ? ExactAverage.unsigned(low, high, count)
                : ExactAverage.signed(low, high, count));
      }
      case MIN, MAX -> {
        switch (valueType) {
          case BOOL -> out.setBoolean(row, bit(entries, index, first));
          case INT8, UINT8 -> out.setByte(row, readByte(entries, index, first));
          case INT16, UINT16 -> out.setShort(row, readShort(entries, index, first));
          case INT32, UINT32 -> out.setInt(row, readInt(entries, index, first));
          case INT64, UINT64, DOUBLE -> out.setLong(row, readLong(entries, index, first));
          case FLOAT -> out.setInt(row, readInt(entries, index, first));
          case INT128, UINT128, INTERVAL ->
              out.setInt128(
                  row, readInt128(entries, index, first, 0), readInt128(entries, index, first, 8));
          case STRING ->
              throw new IllegalStateException("a STRING result is copied with copyString");
          case INTERNAL_ID -> throw new IllegalStateException(kind + " over " + valueType);
        }
      }
      case PLUGIN -> plugin.write(out, row, plugin.finish(readLong(entries, index, first)));
      case COLLECT -> throw new IllegalStateException("a COLLECT result is written with writeList");
    }
  }

  /**
   * Writes entry {@code index}'s {@code COLLECT} list, its elements in arrival order, as the valid
   * list at {@code row} of the vector {@code writer} is bound to.
   */
  public void writeList(AggregateEntries entries, int index, ListWriter writer, int row) {
    if (kind != AggregateKind.COLLECT) {
      throw new IllegalStateException(kind + " has no list result");
    }
    if (valueType == null) {
      CollectLists.writeNested(entries, index, writer, row, elementGroup(), idField, first, second);
    } else {
      CollectLists.write(entries, index, writer, row, valueType, first, second);
    }
  }

  /** The byte length of entry {@code index}'s non-null {@code STRING} result. */
  public int stringLength(AggregateEntries entries, int index) {
    return entries.region(index).get(NativeLayouts.LE_INT, viewAt(entries, index));
  }

  /** Copies entry {@code index}'s non-null {@code STRING} result to {@code out} at {@code at}. */
  public void copyString(AggregateEntries entries, int index, MemorySegment out, long at) {
    MemorySegment region = entries.region(index);
    long view = viewAt(entries, index);
    int length = region.get(NativeLayouts.LE_INT, view);
    if (length <= INLINE) {
      MemorySegment.copy(region, view + 4, out, at, length);
    } else {
      MemorySegment buffer =
          entries.store(index).buffer(region.get(NativeLayouts.LE_INT, view + 8));
      MemorySegment.copy(
          buffer,
          Integer.toUnsignedLong(region.get(NativeLayouts.LE_INT, view + 12)),
          out,
          at,
          length);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // MIN and MAX.

  /** The largest string an Arrow {@code Utf8View} view holds inline. */
  private static final int INLINE = 12;

  /** Offers each valid argument row to its entry; one value-type dispatch per call, then a loop. */
  private void offerEach(
      AggregateEntries entries, int count, VectorView argument, int[] positions) {
    if (count > 0 && offersByArea(valueType)) {
      int areas = entries.groupByArea(count);
      int from = 0;
      for (int area = 0; area < areas; area++) {
        int to = entries.areaEnds[area];
        offerEachInArea(entries, area, from, to, argument, positions);
        from = to;
      }
      return;
    }
    if (count == 0) {
      return;
    }
    switch (valueType) {
      case STRING -> offerEachString(entries, count, argument, positions);
      case INTERNAL_ID -> throw new IllegalStateException(kind + " over " + valueType);
      case BOOL,
          INT8,
          INT16,
          INT32,
          INT64,
          UINT8,
          UINT16,
          UINT32,
          UINT64,
          FLOAT,
          DOUBLE,
          INT128,
          UINT128,
          INTERVAL ->
          throw new IllegalStateException(valueType + " offers per area");
    }
  }

  /**
   * Offers each valid string argument row to its entry, reading the argument's validity, offsets
   * and bytes through local copies. The entry's state stays per entry: a string's stored form lives
   * inline or in the entry's out-of-line store.
   */
  private void offerEachString(
      AggregateEntries entries, int count, VectorView argument, int[] positions) {
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    MemorySegment offsets = argument.offsets();
    long base = argument.base();
    for (int i = 0; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long start = offsets.get(NativeLayouts.LE_INT, row << 2) & 0xFFFFFFFFL;
      long end = offsets.get(NativeLayouts.LE_INT, (row + 1) << 2) & 0xFFFFFFFFL;
      offerBytes(entries, i, data, start, (int) (end - start));
    }
  }

  /**
   * Whether {@link #offerEach} runs per state area for {@code type}: the fixed-width types, {@code
   * BOOL} and the 128-bit types included.
   */
  private static boolean offersByArea(KeyType type) {
    return switch (type) {
      case BOOL, INT8, INT16, INT32, INT64, UINT8, UINT16, UINT32, UINT64, FLOAT, DOUBLE -> true;
      case INT128, UINT128, INTERVAL -> true;
      case STRING, INTERNAL_ID -> false;
    };
  }

  /**
   * {@link #offerEach} over the entries {@code byArea[from, to)} of {@link
   * AggregateEntries#groupByArea}, which all live in slot {@code area}'s state area, for a type of
   * {@link #offersByArea}: the area's segment and column starts are locals and the argument is read
   * through local copies of its segments, so the per-row loop reads no slot and no view field. Each
   * row runs the single offer's step on its entry; an entry's rows keep their order.
   */
  private void offerEachInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    // One small method per type, as for the order-key encoders.
    switch (valueType) {
      case INT8 -> offerInt8sInArea(entries, area, from, to, argument, positions);
      case INT16 -> offerInt16sInArea(entries, area, from, to, argument, positions);
      case INT32 -> offerInt32sInArea(entries, area, from, to, argument, positions);
      case INT64 -> offerInt64sInArea(entries, area, from, to, argument, positions);
      case UINT8 -> offerUInt8sInArea(entries, area, from, to, argument, positions);
      case UINT16 -> offerUInt16sInArea(entries, area, from, to, argument, positions);
      case UINT32 -> offerUInt32sInArea(entries, area, from, to, argument, positions);
      case UINT64 -> offerUInt64sInArea(entries, area, from, to, argument, positions);
      case FLOAT -> offerFloatsInArea(entries, area, from, to, argument, positions);
      case DOUBLE -> offerDoublesInArea(entries, area, from, to, argument, positions);
      case BOOL -> offerBoolsInArea(entries, area, from, to, argument, positions);
      case INT128, UINT128 -> offer128sInArea(entries, area, from, to, argument, positions);
      case INTERVAL -> offerIntervalsInArea(entries, area, from, to, argument, positions);
      case STRING, INTERNAL_ID ->
          throw new IllegalStateException("no per-area offer over " + valueType);
    }
  }

  private void offerBoolsInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      boolean value = Validity.isValid(data, row);
      long entry = rows[i];
      int mask = 1 << (entry & 7);
      long seenAt = seenBits + (entry >>> 3);
      int seenByte = region.get(ValueLayout.JAVA_BYTE, seenAt);
      long valueAt = values + (entry >>> 3);
      int valueByte = region.get(ValueLayout.JAVA_BYTE, valueAt);
      boolean seen = (seenByte & mask) != 0;
      if (!seen || winsBool(value, (valueByte & mask) != 0)) {
        region.set(
            ValueLayout.JAVA_BYTE, valueAt, (byte) (value ? valueByte | mask : valueByte & ~mask));
      }
      if (!seen) {
        region.set(ValueLayout.JAVA_BYTE, seenAt, (byte) (seenByte | mask));
      }
    }
  }

  /** The comparison definitions of the value's signedness, high word first. */
  private void offer128sInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    boolean unsigned = valueType == KeyType.UINT128;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long low = data.get(NativeLayouts.LE_LONG, row << 4);
      long high = data.get(NativeLayouts.LE_LONG, (row << 4) + 8);
      long entry = rows[i];
      long valueAt = values + (entry << 4);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) != 0) {
        long storedLow = region.get(NativeLayouts.LE_LONG, valueAt);
        long storedHigh = region.get(NativeLayouts.LE_LONG, valueAt + 8);
        boolean wins =
            min
                ? unsigned
                    ? Int128Definitions.lessThanUInt128(low, high, storedLow, storedHigh)
                    : Int128Definitions.lessThanInt128(low, high, storedLow, storedHigh)
                : unsigned
                    ? Int128Definitions.greaterThanUInt128(low, high, storedLow, storedHigh)
                    : Int128Definitions.greaterThanInt128(low, high, storedLow, storedHigh);
        if (!wins) {
          continue;
        }
      } else {
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      }
      region.set(NativeLayouts.LE_LONG, valueAt, low);
      region.set(NativeLayouts.LE_LONG, valueAt + 8, high);
    }
  }

  /**
   * The normalized interval comparison, storing the canonical spelling of a winner, so the state
   * does not depend on which of several equal spellings arrived first.
   */
  private void offerIntervalsInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long word0 = data.get(NativeLayouts.LE_LONG, row << 4);
      long micros = data.get(NativeLayouts.LE_LONG, (row << 4) + 8);
      long entry = rows[i];
      long valueAt = values + (entry << 4);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) != 0) {
        long storedWord0 = region.get(NativeLayouts.LE_LONG, valueAt);
        long storedMicros = region.get(NativeLayouts.LE_LONG, valueAt + 8);
        boolean wins =
            min
                ? IntervalDefinitions.lessThanInterval(word0, micros, storedWord0, storedMicros)
                : IntervalDefinitions.greaterThanInterval(word0, micros, storedWord0, storedMicros);
        if (!wins) {
          continue;
        }
      } else {
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      }
      region.set(NativeLayouts.LE_LONG, valueAt, IntervalMath.canonicalWord0(word0, micros));
      region.set(NativeLayouts.LE_LONG, valueAt + 8, IntervalMath.canonicalMicros(word0, micros));
    }
  }

  private void offerInt8sInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      byte value = data.get(ValueLayout.JAVA_BYTE, row);
      long entry = rows[i];
      long valueAt = values + (entry);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) == 0) {
        region.set(ValueLayout.JAVA_BYTE, valueAt, value);
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      } else if (min
          ? ComparisonDefinitions.lessThanInt8(value, region.get(ValueLayout.JAVA_BYTE, valueAt))
          : ComparisonDefinitions.greaterThanInt8(
              value, region.get(ValueLayout.JAVA_BYTE, valueAt))) {
        region.set(ValueLayout.JAVA_BYTE, valueAt, value);
      }
    }
  }

  private void offerInt16sInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      short value = data.get(NativeLayouts.LE_SHORT, row << 1);
      long entry = rows[i];
      long valueAt = values + (entry << 1);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) == 0) {
        region.set(NativeLayouts.LE_SHORT, valueAt, value);
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      } else if (min
          ? ComparisonDefinitions.lessThanInt16(value, region.get(NativeLayouts.LE_SHORT, valueAt))
          : ComparisonDefinitions.greaterThanInt16(
              value, region.get(NativeLayouts.LE_SHORT, valueAt))) {
        region.set(NativeLayouts.LE_SHORT, valueAt, value);
      }
    }
  }

  private void offerInt32sInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      int value = data.get(NativeLayouts.LE_INT, row << 2);
      long entry = rows[i];
      long valueAt = values + (entry << 2);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) == 0) {
        region.set(NativeLayouts.LE_INT, valueAt, value);
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      } else if (min
          ? ComparisonDefinitions.lessThanInt32(value, region.get(NativeLayouts.LE_INT, valueAt))
          : ComparisonDefinitions.greaterThanInt32(
              value, region.get(NativeLayouts.LE_INT, valueAt))) {
        region.set(NativeLayouts.LE_INT, valueAt, value);
      }
    }
  }

  private void offerInt64sInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = data.get(NativeLayouts.LE_LONG, row << 3);
      long entry = rows[i];
      long valueAt = values + (entry << 3);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) == 0) {
        region.set(NativeLayouts.LE_LONG, valueAt, value);
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      } else if (min
          ? ComparisonDefinitions.lessThanInt64(value, region.get(NativeLayouts.LE_LONG, valueAt))
          : ComparisonDefinitions.greaterThanInt64(
              value, region.get(NativeLayouts.LE_LONG, valueAt))) {
        region.set(NativeLayouts.LE_LONG, valueAt, value);
      }
    }
  }

  private void offerUInt8sInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      byte value = data.get(ValueLayout.JAVA_BYTE, row);
      long entry = rows[i];
      long valueAt = values + (entry);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) == 0) {
        region.set(ValueLayout.JAVA_BYTE, valueAt, value);
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      } else if (min
          ? ComparisonDefinitions.lessThanUInt8(value, region.get(ValueLayout.JAVA_BYTE, valueAt))
          : ComparisonDefinitions.greaterThanUInt8(
              value, region.get(ValueLayout.JAVA_BYTE, valueAt))) {
        region.set(ValueLayout.JAVA_BYTE, valueAt, value);
      }
    }
  }

  private void offerUInt16sInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      short value = data.get(NativeLayouts.LE_SHORT, row << 1);
      long entry = rows[i];
      long valueAt = values + (entry << 1);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) == 0) {
        region.set(NativeLayouts.LE_SHORT, valueAt, value);
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      } else if (min
          ? ComparisonDefinitions.lessThanUInt16(value, region.get(NativeLayouts.LE_SHORT, valueAt))
          : ComparisonDefinitions.greaterThanUInt16(
              value, region.get(NativeLayouts.LE_SHORT, valueAt))) {
        region.set(NativeLayouts.LE_SHORT, valueAt, value);
      }
    }
  }

  private void offerUInt32sInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      int value = data.get(NativeLayouts.LE_INT, row << 2);
      long entry = rows[i];
      long valueAt = values + (entry << 2);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) == 0) {
        region.set(NativeLayouts.LE_INT, valueAt, value);
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      } else if (min
          ? ComparisonDefinitions.lessThanUInt32(value, region.get(NativeLayouts.LE_INT, valueAt))
          : ComparisonDefinitions.greaterThanUInt32(
              value, region.get(NativeLayouts.LE_INT, valueAt))) {
        region.set(NativeLayouts.LE_INT, valueAt, value);
      }
    }
  }

  private void offerUInt64sInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = data.get(NativeLayouts.LE_LONG, row << 3);
      long entry = rows[i];
      long valueAt = values + (entry << 3);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) == 0) {
        region.set(NativeLayouts.LE_LONG, valueAt, value);
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      } else if (min
          ? ComparisonDefinitions.lessThanUInt64(value, region.get(NativeLayouts.LE_LONG, valueAt))
          : ComparisonDefinitions.greaterThanUInt64(
              value, region.get(NativeLayouts.LE_LONG, valueAt))) {
        region.set(NativeLayouts.LE_LONG, valueAt, value);
      }
    }
  }

  private void offerFloatsInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      float value = data.get(NativeLayouts.LE_FLOAT, row << 2);
      long entry = rows[i];
      long valueAt = values + (entry << 2);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) == 0) {
        region.set(NativeLayouts.LE_INT, valueAt, Float.floatToIntBits(value));
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      } else if (min
          ? ComparisonDefinitions.totalLessThanFloat(
              value, Float.intBitsToFloat(region.get(NativeLayouts.LE_INT, valueAt)))
          : ComparisonDefinitions.totalGreaterThanFloat(
              value, Float.intBitsToFloat(region.get(NativeLayouts.LE_INT, valueAt)))) {
        region.set(NativeLayouts.LE_INT, valueAt, Float.floatToIntBits(value));
      }
    }
  }

  private void offerDoublesInArea(
      AggregateEntries entries, int area, int from, int to, VectorView argument, int[] positions) {
    MemorySegment region = entries.regions[area];
    long values = entries.bases[area] + entries.capacities[area] * first;
    long seenBits = entries.bases[area] + entries.capacities[area] * second;
    long[] rows = entries.rows;
    int[] byArea = entries.byArea;
    boolean nullable = argument.mayHaveNulls();
    MemorySegment validity = nullable ? argument.validity() : MemorySegment.NULL;
    MemorySegment data = argument.data();
    long base = argument.base();
    boolean min = kind == AggregateKind.MIN;
    for (int k = from; k < to; k++) {
      int i = byArea[k];
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      double value = data.get(NativeLayouts.LE_DOUBLE, row << 3);
      long entry = rows[i];
      long valueAt = values + (entry << 3);
      long bitAt = seenBits + (entry >>> 3);
      int bits = region.get(ValueLayout.JAVA_BYTE, bitAt);
      int mask = 1 << (entry & 7);
      if ((bits & mask) == 0) {
        region.set(NativeLayouts.LE_LONG, valueAt, Double.doubleToLongBits(value));
        region.set(ValueLayout.JAVA_BYTE, bitAt, (byte) (bits | mask));
      } else if (min
          ? ComparisonDefinitions.totalLessThanDouble(
              value, Double.longBitsToDouble(region.get(NativeLayouts.LE_LONG, valueAt)))
          : ComparisonDefinitions.totalGreaterThanDouble(
              value, Double.longBitsToDouble(region.get(NativeLayouts.LE_LONG, valueAt)))) {
        region.set(NativeLayouts.LE_LONG, valueAt, Double.doubleToLongBits(value));
      }
    }
  }

  /**
   * {@link #offerAll} over a null-free batch of an integer type ({@code INT8} to {@code UINT64},
   * the temporal types included) or of {@code FLOAT} or {@code DOUBLE} under their total order:
   * their order is total, so the batch's extreme is the same in any row order, and offering it once
   * with the single-row step leaves the state that offering every row would. The extreme is a
   * branch-free loop, over the row range without reading the positions when they are contiguous
   * (ascending and unique, so the span equals the count). Returns {@code false}, touching nothing,
   * for the other types.
   */
  private boolean offerBatchExtreme(
      AggregateEntries entries,
      int index,
      MemorySegment data,
      long base,
      int[] positions,
      int count) {
    boolean min = kind == AggregateKind.MIN;
    boolean contiguous = positions[count - 1] - positions[0] == count - 1;
    switch (valueType) {
      case INT8 ->
          offerInt8(
              entries,
              index,
              (byte) byteExtreme(data, base, positions, count, contiguous, false, min));
      case UINT8 ->
          offerUInt8(
              entries,
              index,
              (byte) byteExtreme(data, base, positions, count, contiguous, true, min));
      case INT16 ->
          offerInt16(
              entries,
              index,
              (short) shortExtreme(data, base, positions, count, contiguous, false, min));
      case UINT16 ->
          offerUInt16(
              entries,
              index,
              (short) shortExtreme(data, base, positions, count, contiguous, true, min));
      case INT32 ->
          offerInt32(
              entries,
              index,
              (int) intExtreme(data, base, positions, count, contiguous, false, min));
      case UINT32 ->
          offerUInt32(
              entries,
              index,
              (int) intExtreme(data, base, positions, count, contiguous, true, min));
      case INT64 ->
          offerInt64(
              entries, index, longExtreme(data, base, positions, count, contiguous, false, min));
      case UINT64 ->
          offerUInt64(
              entries, index, longExtreme(data, base, positions, count, contiguous, true, min));
      case FLOAT ->
          offerFloat(
              entries,
              index,
              Float.intBitsToFloat(floatExtreme(data, base, positions, count, contiguous, min)));
      case DOUBLE ->
          offerDouble(
              entries,
              index,
              Double.longBitsToDouble(
                  doubleExtreme(data, base, positions, count, contiguous, min)));
      case BOOL, STRING, INT128, UINT128, INTERVAL, INTERNAL_ID -> {
        return false;
      }
    }
    return true;
  }

  /**
   * The canonical bits of a batch's {@code DOUBLE} extreme under the {@link Double#compare} total
   * order: each value's canonical bits map to a signed key whose order is that total order ({@code
   * bits ^ ((bits >> 63) >>> 1)} flips every bit but the sign of a negative value), and the map is
   * its own inverse.
   */
  private static long doubleExtreme(
      MemorySegment data, long base, int[] positions, int count, boolean contiguous, boolean min) {
    long extreme = min ? Long.MAX_VALUE : Long.MIN_VALUE;
    if (contiguous) {
      long from = base + positions[0];
      for (int i = 0; i < count; i++) {
        long bits = Double.doubleToLongBits(data.get(NativeLayouts.LE_DOUBLE, (from + i) << 3));
        long key = bits ^ ((bits >> 63) >>> 1);
        extreme = min ? Math.min(extreme, key) : Math.max(extreme, key);
      }
    } else {
      for (int i = 0; i < count; i++) {
        long bits =
            Double.doubleToLongBits(data.get(NativeLayouts.LE_DOUBLE, (base + positions[i]) << 3));
        long key = bits ^ ((bits >> 63) >>> 1);
        extreme = min ? Math.min(extreme, key) : Math.max(extreme, key);
      }
    }
    return extreme ^ ((extreme >> 63) >>> 1);
  }

  /** {@link #doubleExtreme} for {@code FLOAT}, under {@link Float#compare}. */
  private static int floatExtreme(
      MemorySegment data, long base, int[] positions, int count, boolean contiguous, boolean min) {
    int extreme = min ? Integer.MAX_VALUE : Integer.MIN_VALUE;
    if (contiguous) {
      long from = base + positions[0];
      for (int i = 0; i < count; i++) {
        int bits = Float.floatToIntBits(data.get(NativeLayouts.LE_FLOAT, (from + i) << 2));
        int key = bits ^ ((bits >> 31) >>> 1);
        extreme = min ? Math.min(extreme, key) : Math.max(extreme, key);
      }
    } else {
      for (int i = 0; i < count; i++) {
        int bits =
            Float.floatToIntBits(data.get(NativeLayouts.LE_FLOAT, (base + positions[i]) << 2));
        int key = bits ^ ((bits >> 31) >>> 1);
        extreme = min ? Math.min(extreme, key) : Math.max(extreme, key);
      }
    }
    return extreme ^ ((extreme >> 31) >>> 1);
  }

  // The extreme of a batch's values, widened to long so that unsigned values order correctly.
  // One small method per width, as for the per-area offers.

  private static long byteExtreme(
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean contiguous,
      boolean unsigned,
      boolean min) {
    long extreme = min ? Long.MAX_VALUE : Long.MIN_VALUE;
    if (contiguous) {
      long from = base + positions[0];
      for (int i = 0; i < count; i++) {
        byte value = data.get(ValueLayout.JAVA_BYTE, from + i);
        long widened = unsigned ? value & 0xFFL : value;
        extreme = min ? Math.min(extreme, widened) : Math.max(extreme, widened);
      }
    } else {
      for (int i = 0; i < count; i++) {
        byte value = data.get(ValueLayout.JAVA_BYTE, base + positions[i]);
        long widened = unsigned ? value & 0xFFL : value;
        extreme = min ? Math.min(extreme, widened) : Math.max(extreme, widened);
      }
    }
    return extreme;
  }

  private static long shortExtreme(
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean contiguous,
      boolean unsigned,
      boolean min) {
    long extreme = min ? Long.MAX_VALUE : Long.MIN_VALUE;
    if (contiguous) {
      long from = base + positions[0];
      for (int i = 0; i < count; i++) {
        short value = data.get(NativeLayouts.LE_SHORT, (from + i) << 1);
        long widened = unsigned ? value & 0xFFFFL : value;
        extreme = min ? Math.min(extreme, widened) : Math.max(extreme, widened);
      }
    } else {
      for (int i = 0; i < count; i++) {
        short value = data.get(NativeLayouts.LE_SHORT, (base + positions[i]) << 1);
        long widened = unsigned ? value & 0xFFFFL : value;
        extreme = min ? Math.min(extreme, widened) : Math.max(extreme, widened);
      }
    }
    return extreme;
  }

  private static long intExtreme(
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean contiguous,
      boolean unsigned,
      boolean min) {
    long extreme = min ? Long.MAX_VALUE : Long.MIN_VALUE;
    if (contiguous) {
      long from = base + positions[0];
      for (int i = 0; i < count; i++) {
        int value = data.get(NativeLayouts.LE_INT, (from + i) << 2);
        long widened = unsigned ? value & 0xFFFFFFFFL : value;
        extreme = min ? Math.min(extreme, widened) : Math.max(extreme, widened);
      }
    } else {
      for (int i = 0; i < count; i++) {
        int value = data.get(NativeLayouts.LE_INT, (base + positions[i]) << 2);
        long widened = unsigned ? value & 0xFFFFFFFFL : value;
        extreme = min ? Math.min(extreme, widened) : Math.max(extreme, widened);
      }
    }
    return extreme;
  }

  /** As {@link #byteExtreme}; an unsigned value is compared with its sign bit flipped. */
  private static long longExtreme(
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean contiguous,
      boolean unsigned,
      boolean min) {
    long flip = unsigned ? Long.MIN_VALUE : 0L;
    long extreme = min ? Long.MAX_VALUE : Long.MIN_VALUE;
    if (contiguous) {
      long from = base + positions[0];
      for (int i = 0; i < count; i++) {
        long value = data.get(NativeLayouts.LE_LONG, (from + i) << 3) ^ flip;
        extreme = min ? Math.min(extreme, value) : Math.max(extreme, value);
      }
    } else {
      for (int i = 0; i < count; i++) {
        long value = data.get(NativeLayouts.LE_LONG, (base + positions[i]) << 3) ^ flip;
        extreme = min ? Math.min(extreme, value) : Math.max(extreme, value);
      }
    }
    return extreme ^ flip;
  }

  /**
   * Offers every selected argument row to one entry. A null-free integer or floating batch offers
   * its extreme once ({@link #offerBatchExtreme}). Otherwise the entry's stored value and seen bit
   * are read once into locals, every row runs the same replace-if-better step as a single offer
   * would, in row order, and the entry is written once: the result equals offering the rows one by
   * one. The argument is read through local copies of its segments, so the per-row loop touches no
   * field and no entry state.
   */
  private void offerAll(
      AggregateEntries entries, int index, VectorView view, int[] positions, int count) {
    boolean nullable = view.mayHaveNulls();
    MemorySegment validity = nullable ? view.validity() : null;
    MemorySegment data = view.data();
    long base = view.base();
    boolean min = kind == AggregateKind.MIN;
    if (!nullable && count > 0 && offerBatchExtreme(entries, index, data, base, positions, count)) {
      return;
    }
    switch (valueType) {
      case INT8 ->
          offerAllInt8s(entries, index, nullable, validity, data, base, positions, count, min);
      case INT16 ->
          offerAllInt16s(entries, index, nullable, validity, data, base, positions, count, min);
      case INT32 ->
          offerAllInt32s(entries, index, nullable, validity, data, base, positions, count, min);
      case INT64 ->
          offerAllInt64s(entries, index, nullable, validity, data, base, positions, count, min);
      case UINT8 ->
          offerAllUInt8s(entries, index, nullable, validity, data, base, positions, count, min);
      case UINT16 ->
          offerAllUInt16s(entries, index, nullable, validity, data, base, positions, count, min);
      case UINT32 ->
          offerAllUInt32s(entries, index, nullable, validity, data, base, positions, count, min);
      case UINT64 ->
          offerAllUInt64s(entries, index, nullable, validity, data, base, positions, count, min);
      case FLOAT ->
          offerAllFloats(entries, index, nullable, validity, data, base, positions, count, min);
      case DOUBLE ->
          offerAllDoubles(entries, index, nullable, validity, data, base, positions, count, min);
      case BOOL ->
          offerAllBools(entries, index, nullable, validity, data, base, positions, count, min);
      case INT128, UINT128 ->
          offerAll128s(entries, index, nullable, validity, data, base, positions, count);
      case INTERVAL ->
          offerAllIntervals(entries, index, nullable, validity, data, base, positions, count);
      case STRING -> offerStrings(entries, index, view, positions, count);
      case INTERNAL_ID -> throw new IllegalStateException(kind + " over " + valueType);
    }
  }

  private void offerAllInt8s(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    int from = 0;
    byte best;
    if (seen) {
      best = readByte(entries, index, first);
    } else {
      from = firstValid(nullable, validity, base, positions, count);
      if (from == count) {
        return;
      }
      best = data.get(ValueLayout.JAVA_BYTE, ((base + positions[from])));
      from++;
    }
    byte result = extremeOfInt8s(nullable, validity, data, base, positions, from, count, min, best);
    if (!seen || result != best) {
      writeByte(entries, index, first, result);
      setBit(entries, index, second);
    }
  }

  /** The extreme of {@code best} and the valid rows {@code [from, count)}, in row order. */
  private static byte extremeOfInt8s(
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int from,
      int count,
      boolean min,
      byte best) {
    for (int i = from; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      byte value = data.get(ValueLayout.JAVA_BYTE, row);
      if (min
          ? ComparisonDefinitions.lessThanInt8(value, best)
          : ComparisonDefinitions.greaterThanInt8(value, best)) {
        best = value;
      }
    }
    return best;
  }

  private void offerAllInt16s(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    int from = 0;
    short best;
    if (seen) {
      best = readShort(entries, index, first);
    } else {
      from = firstValid(nullable, validity, base, positions, count);
      if (from == count) {
        return;
      }
      best = data.get(NativeLayouts.LE_SHORT, ((base + positions[from]) << 1));
      from++;
    }
    short result =
        extremeOfInt16s(nullable, validity, data, base, positions, from, count, min, best);
    if (!seen || result != best) {
      writeShort(entries, index, first, result);
      setBit(entries, index, second);
    }
  }

  /** The extreme of {@code best} and the valid rows {@code [from, count)}, in row order. */
  private static short extremeOfInt16s(
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int from,
      int count,
      boolean min,
      short best) {
    for (int i = from; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      short value = data.get(NativeLayouts.LE_SHORT, row << 1);
      if (min
          ? ComparisonDefinitions.lessThanInt16(value, best)
          : ComparisonDefinitions.greaterThanInt16(value, best)) {
        best = value;
      }
    }
    return best;
  }

  private void offerAllInt32s(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    int from = 0;
    int best;
    if (seen) {
      best = readInt(entries, index, first);
    } else {
      from = firstValid(nullable, validity, base, positions, count);
      if (from == count) {
        return;
      }
      best = data.get(NativeLayouts.LE_INT, ((base + positions[from]) << 2));
      from++;
    }
    int result = extremeOfInt32s(nullable, validity, data, base, positions, from, count, min, best);
    if (!seen || result != best) {
      writeInt(entries, index, first, result);
      setBit(entries, index, second);
    }
  }

  /** The extreme of {@code best} and the valid rows {@code [from, count)}, in row order. */
  private static int extremeOfInt32s(
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int from,
      int count,
      boolean min,
      int best) {
    for (int i = from; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      int value = data.get(NativeLayouts.LE_INT, row << 2);
      if (min
          ? ComparisonDefinitions.lessThanInt32(value, best)
          : ComparisonDefinitions.greaterThanInt32(value, best)) {
        best = value;
      }
    }
    return best;
  }

  private void offerAllInt64s(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    int from = 0;
    long best;
    if (seen) {
      best = readLong(entries, index, first);
    } else {
      from = firstValid(nullable, validity, base, positions, count);
      if (from == count) {
        return;
      }
      best = data.get(NativeLayouts.LE_LONG, ((base + positions[from]) << 3));
      from++;
    }
    long result =
        extremeOfInt64s(nullable, validity, data, base, positions, from, count, min, best);
    if (!seen || result != best) {
      writeLong(entries, index, first, result);
      setBit(entries, index, second);
    }
  }

  /** The extreme of {@code best} and the valid rows {@code [from, count)}, in row order. */
  private static long extremeOfInt64s(
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int from,
      int count,
      boolean min,
      long best) {
    for (int i = from; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = data.get(NativeLayouts.LE_LONG, row << 3);
      if (min
          ? ComparisonDefinitions.lessThanInt64(value, best)
          : ComparisonDefinitions.greaterThanInt64(value, best)) {
        best = value;
      }
    }
    return best;
  }

  private void offerAllUInt8s(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    int from = 0;
    byte best;
    if (seen) {
      best = readByte(entries, index, first);
    } else {
      from = firstValid(nullable, validity, base, positions, count);
      if (from == count) {
        return;
      }
      best = data.get(ValueLayout.JAVA_BYTE, ((base + positions[from])));
      from++;
    }
    byte result =
        extremeOfUInt8s(nullable, validity, data, base, positions, from, count, min, best);
    if (!seen || result != best) {
      writeByte(entries, index, first, result);
      setBit(entries, index, second);
    }
  }

  /** The extreme of {@code best} and the valid rows {@code [from, count)}, in row order. */
  private static byte extremeOfUInt8s(
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int from,
      int count,
      boolean min,
      byte best) {
    for (int i = from; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      byte value = data.get(ValueLayout.JAVA_BYTE, row);
      if (min
          ? ComparisonDefinitions.lessThanUInt8(value, best)
          : ComparisonDefinitions.greaterThanUInt8(value, best)) {
        best = value;
      }
    }
    return best;
  }

  private void offerAllUInt16s(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    int from = 0;
    short best;
    if (seen) {
      best = readShort(entries, index, first);
    } else {
      from = firstValid(nullable, validity, base, positions, count);
      if (from == count) {
        return;
      }
      best = data.get(NativeLayouts.LE_SHORT, ((base + positions[from]) << 1));
      from++;
    }
    short result =
        extremeOfUInt16s(nullable, validity, data, base, positions, from, count, min, best);
    if (!seen || result != best) {
      writeShort(entries, index, first, result);
      setBit(entries, index, second);
    }
  }

  /** The extreme of {@code best} and the valid rows {@code [from, count)}, in row order. */
  private static short extremeOfUInt16s(
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int from,
      int count,
      boolean min,
      short best) {
    for (int i = from; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      short value = data.get(NativeLayouts.LE_SHORT, row << 1);
      if (min
          ? ComparisonDefinitions.lessThanUInt16(value, best)
          : ComparisonDefinitions.greaterThanUInt16(value, best)) {
        best = value;
      }
    }
    return best;
  }

  private void offerAllUInt32s(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    int from = 0;
    int best;
    if (seen) {
      best = readInt(entries, index, first);
    } else {
      from = firstValid(nullable, validity, base, positions, count);
      if (from == count) {
        return;
      }
      best = data.get(NativeLayouts.LE_INT, ((base + positions[from]) << 2));
      from++;
    }
    int result =
        extremeOfUInt32s(nullable, validity, data, base, positions, from, count, min, best);
    if (!seen || result != best) {
      writeInt(entries, index, first, result);
      setBit(entries, index, second);
    }
  }

  /** The extreme of {@code best} and the valid rows {@code [from, count)}, in row order. */
  private static int extremeOfUInt32s(
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int from,
      int count,
      boolean min,
      int best) {
    for (int i = from; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      int value = data.get(NativeLayouts.LE_INT, row << 2);
      if (min
          ? ComparisonDefinitions.lessThanUInt32(value, best)
          : ComparisonDefinitions.greaterThanUInt32(value, best)) {
        best = value;
      }
    }
    return best;
  }

  private void offerAllUInt64s(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    int from = 0;
    long best;
    if (seen) {
      best = readLong(entries, index, first);
    } else {
      from = firstValid(nullable, validity, base, positions, count);
      if (from == count) {
        return;
      }
      best = data.get(NativeLayouts.LE_LONG, ((base + positions[from]) << 3));
      from++;
    }
    long result =
        extremeOfUInt64s(nullable, validity, data, base, positions, from, count, min, best);
    if (!seen || result != best) {
      writeLong(entries, index, first, result);
      setBit(entries, index, second);
    }
  }

  /** The extreme of {@code best} and the valid rows {@code [from, count)}, in row order. */
  private static long extremeOfUInt64s(
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int from,
      int count,
      boolean min,
      long best) {
    for (int i = from; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      long value = data.get(NativeLayouts.LE_LONG, row << 3);
      if (min
          ? ComparisonDefinitions.lessThanUInt64(value, best)
          : ComparisonDefinitions.greaterThanUInt64(value, best)) {
        best = value;
      }
    }
    return best;
  }

  private void offerAllFloats(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    float best = seen ? Float.intBitsToFloat(readInt(entries, index, first)) : 0;
    boolean changed = false;
    for (int i = 0; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      float value = data.get(NativeLayouts.LE_FLOAT, row << 2);
      if (!seen
          || (min
              ? ComparisonDefinitions.totalLessThanFloat(value, best)
              : ComparisonDefinitions.totalGreaterThanFloat(value, best))) {
        best = value;
        seen = true;
        changed = true;
      }
    }
    if (changed) {
      writeInt(entries, index, first, Float.floatToIntBits(best));
      setBit(entries, index, second);
    }
  }

  private void offerAllDoubles(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    double best = seen ? Double.longBitsToDouble(readLong(entries, index, first)) : 0;
    boolean changed = false;
    for (int i = 0; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      double value = data.get(NativeLayouts.LE_DOUBLE, row << 3);
      if (!seen
          || (min
              ? ComparisonDefinitions.totalLessThanDouble(value, best)
              : ComparisonDefinitions.totalGreaterThanDouble(value, best))) {
        best = value;
        seen = true;
        changed = true;
      }
    }
    if (changed) {
      writeLong(entries, index, first, Double.doubleToLongBits(best));
      setBit(entries, index, second);
    }
  }

  private void offerAllBools(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count,
      boolean min) {
    boolean seen = bit(entries, index, second);
    boolean best = seen && bit(entries, index, first);
    boolean changed = false;
    for (int i = 0; i < count; i++) {
      long row = base + positions[i];
      if (nullable && !Validity.isValid(validity, row)) {
        continue;
      }
      boolean value = Validity.isValid(data, row);
      if (!seen
          || (min
              ? ComparisonDefinitions.lessThanBool(value, best)
              : ComparisonDefinitions.greaterThanBool(value, best))) {
        best = value;
        seen = true;
        changed = true;
      }
    }
    if (changed) {
      assignBit(entries, index, first, best);
      setBit(entries, index, second);
    }
  }

  /** The first position in {@code [0, count)} whose row is valid, or {@code count}. */
  private static int firstValid(
      boolean nullable, MemorySegment validity, long base, int[] positions, int count) {
    if (!nullable) {
      return 0;
    }
    int i = 0;
    while (i < count && !Validity.isValid(validity, base + positions[i])) {
      i++;
    }
    return i;
  }

  private void offerAll128s(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count) {
    for (int i = 0; i < count; i++) {
      long row = base + positions[i];
      if (!nullable || Validity.isValid(validity, row)) {
        offerInt128(
            entries,
            index,
            data.get(NativeLayouts.LE_LONG, row << 4),
            data.get(NativeLayouts.LE_LONG, (row << 4) + 8));
      }
    }
  }

  private void offerAllIntervals(
      AggregateEntries entries,
      int index,
      boolean nullable,
      MemorySegment validity,
      MemorySegment data,
      long base,
      int[] positions,
      int count) {
    for (int i = 0; i < count; i++) {
      long row = base + positions[i];
      if (!nullable || Validity.isValid(validity, row)) {
        offerInterval(
            entries,
            index,
            data.get(NativeLayouts.LE_LONG, row << 4),
            data.get(NativeLayouts.LE_LONG, (row << 4) + 8));
      }
    }
  }

  /**
   * {@link #offerAll} for strings: the best row so far is tracked as a position of the argument,
   * compared with the next row directly, and stored once; until a row beats the stored string, rows
   * are compared with the stored one.
   */
  private void offerStrings(
      AggregateEntries entries, int index, VectorView view, int[] positions, int count) {
    boolean nullable = view.mayHaveNulls();
    MemorySegment validity = nullable ? view.validity() : null;
    MemorySegment data = view.data();
    MemorySegment offsets = view.offsets();
    long base = view.base();
    boolean seen = bit(entries, index, second);
    int best = -1;
    long bestStart = 0;
    int bestLength = 0;
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      if (nullable && !Validity.isValid(validity, base + position)) {
        continue;
      }
      long row = base + position;
      long start = offsets.get(NativeLayouts.LE_INT, row << 2) & 0xFFFFFFFFL;
      int length =
          (int) ((offsets.get(NativeLayouts.LE_INT, (row + 1) << 2) & 0xFFFFFFFFL) - start);
      boolean wins;
      if (best >= 0) {
        wins =
            better(ScalarFunctions.compareBytes(data, start, length, data, bestStart, bestLength));
      } else {
        wins = !seen || better(compareToStored(data, start, length, entries, index));
      }
      if (wins) {
        best = position;
        bestStart = start;
        bestLength = length;
      }
    }
    if (best >= 0) {
      storeString(entries, index, data, bestStart, bestLength);
      setBit(entries, index, second);
    }
  }

  private void offerBool(AggregateEntries entries, int index, boolean value) {
    boolean seen = bit(entries, index, second);
    if (!seen || winsBool(value, bit(entries, index, first))) {
      assignBit(entries, index, first, value);
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  private void offerInt8(AggregateEntries entries, int index, byte value) {
    boolean seen = bit(entries, index, second);
    if (!seen
        || (kind == AggregateKind.MIN
            ? ComparisonDefinitions.lessThanInt8(value, readByte(entries, index, first))
            : ComparisonDefinitions.greaterThanInt8(value, readByte(entries, index, first)))) {
      writeByte(entries, index, first, value);
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  private void offerInt16(AggregateEntries entries, int index, short value) {
    boolean seen = bit(entries, index, second);
    if (!seen
        || (kind == AggregateKind.MIN
            ? ComparisonDefinitions.lessThanInt16(value, readShort(entries, index, first))
            : ComparisonDefinitions.greaterThanInt16(value, readShort(entries, index, first)))) {
      writeShort(entries, index, first, value);
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  private void offerInt32(AggregateEntries entries, int index, int value) {
    boolean seen = bit(entries, index, second);
    if (!seen
        || (kind == AggregateKind.MIN
            ? ComparisonDefinitions.lessThanInt32(value, readInt(entries, index, first))
            : ComparisonDefinitions.greaterThanInt32(value, readInt(entries, index, first)))) {
      writeInt(entries, index, first, value);
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  /** The comparison definitions of the value's signedness, high word first. */
  private void offerInt128(AggregateEntries entries, int index, long low, long high) {
    if (bit(entries, index, second)) {
      long storedLow = readInt128(entries, index, first, 0);
      long storedHigh = readInt128(entries, index, first, 8);
      boolean unsigned = valueType == KeyType.UINT128;
      boolean wins =
          kind == AggregateKind.MIN
              ? unsigned
                  ? Int128Definitions.lessThanUInt128(low, high, storedLow, storedHigh)
                  : Int128Definitions.lessThanInt128(low, high, storedLow, storedHigh)
              : unsigned
                  ? Int128Definitions.greaterThanUInt128(low, high, storedLow, storedHigh)
                  : Int128Definitions.greaterThanInt128(low, high, storedLow, storedHigh);
      if (!wins) {
        return;
      }
    }
    MemorySegment region = entries.region(index);
    long at = column(entries, index, first) + (entries.rows[index] << 4);
    region.set(NativeLayouts.LE_LONG, at, low);
    region.set(NativeLayouts.LE_LONG, at + 8, high);
    setBit(entries, index, second);
  }

  /** Offers one interval by the normalized order; the state holds its canonical spelling. */
  private void offerInterval(AggregateEntries entries, int index, long word0, long micros) {
    if (bit(entries, index, second)) {
      long storedWord0 = readInt128(entries, index, first, 0);
      long storedMicros = readInt128(entries, index, first, 8);
      boolean wins =
          kind == AggregateKind.MIN
              ? IntervalDefinitions.lessThanInterval(word0, micros, storedWord0, storedMicros)
              : IntervalDefinitions.greaterThanInterval(word0, micros, storedWord0, storedMicros);
      if (!wins) {
        return;
      }
    }
    MemorySegment region = entries.region(index);
    long at = column(entries, index, first) + (entries.rows[index] << 4);
    region.set(NativeLayouts.LE_LONG, at, IntervalMath.canonicalWord0(word0, micros));
    region.set(NativeLayouts.LE_LONG, at + 8, IntervalMath.canonicalMicros(word0, micros));
    setBit(entries, index, second);
  }

  private void offerInt64(AggregateEntries entries, int index, long value) {
    boolean seen = bit(entries, index, second);
    if (!seen
        || (kind == AggregateKind.MIN
            ? ComparisonDefinitions.lessThanInt64(value, readLong(entries, index, first))
            : ComparisonDefinitions.greaterThanInt64(value, readLong(entries, index, first)))) {
      writeLong(entries, index, first, value);
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  /**
   * Native's {@code MinMaxFunction} under the {@link Double#compare} total order: the candidate
   * replaces the stored value when it orders first ({@code MIN}) or last ({@code MAX}); a NaN
   * orders after +inf and is stored as the canonical NaN, so the result does not depend on the
   * processing order. Native uses IEEE {@code <} and {@code >}, under which it does.
   */
  private void offerDouble(AggregateEntries entries, int index, double value) {
    boolean seen = bit(entries, index, second);
    if (!seen
        || (kind == AggregateKind.MIN
            ? ComparisonDefinitions.totalLessThanDouble(
                value, Double.longBitsToDouble(readLong(entries, index, first)))
            : ComparisonDefinitions.totalGreaterThanDouble(
                value, Double.longBitsToDouble(readLong(entries, index, first))))) {
      writeLong(entries, index, first, Double.doubleToLongBits(value));
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  /** {@link #offerDouble} for {@code FLOAT}. */
  private void offerFloat(AggregateEntries entries, int index, float value) {
    boolean seen = bit(entries, index, second);
    if (!seen
        || (kind == AggregateKind.MIN
            ? ComparisonDefinitions.totalLessThanFloat(
                value, Float.intBitsToFloat(readInt(entries, index, first)))
            : ComparisonDefinitions.totalGreaterThanFloat(
                value, Float.intBitsToFloat(readInt(entries, index, first))))) {
      writeInt(entries, index, first, Float.floatToIntBits(value));
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  private void offerUInt8(AggregateEntries entries, int index, byte value) {
    boolean seen = bit(entries, index, second);
    if (!seen
        || (kind == AggregateKind.MIN
            ? ComparisonDefinitions.lessThanUInt8(value, readByte(entries, index, first))
            : ComparisonDefinitions.greaterThanUInt8(value, readByte(entries, index, first)))) {
      writeByte(entries, index, first, value);
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  private void offerUInt16(AggregateEntries entries, int index, short value) {
    boolean seen = bit(entries, index, second);
    if (!seen
        || (kind == AggregateKind.MIN
            ? ComparisonDefinitions.lessThanUInt16(value, readShort(entries, index, first))
            : ComparisonDefinitions.greaterThanUInt16(value, readShort(entries, index, first)))) {
      writeShort(entries, index, first, value);
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  private void offerUInt32(AggregateEntries entries, int index, int value) {
    boolean seen = bit(entries, index, second);
    if (!seen
        || (kind == AggregateKind.MIN
            ? ComparisonDefinitions.lessThanUInt32(value, readInt(entries, index, first))
            : ComparisonDefinitions.greaterThanUInt32(value, readInt(entries, index, first)))) {
      writeInt(entries, index, first, value);
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  private void offerUInt64(AggregateEntries entries, int index, long value) {
    boolean seen = bit(entries, index, second);
    if (!seen
        || (kind == AggregateKind.MIN
            ? ComparisonDefinitions.lessThanUInt64(value, readLong(entries, index, first))
            : ComparisonDefinitions.greaterThanUInt64(value, readLong(entries, index, first)))) {
      writeLong(entries, index, first, value);
    }
    if (!seen) {
      setBit(entries, index, second);
    }
  }

  /** Offers one stored string range to an entry. */
  private void offerBytes(
      AggregateEntries entries, int index, MemorySegment data, long start, int length) {
    if (!bit(entries, index, second)
        || better(compareToStored(data, start, length, entries, index))) {
      storeString(entries, index, data, start, length);
    }
    setBit(entries, index, second);
  }

  /** Offers another entry's stored value to an entry; one value-type dispatch per call. */
  private void offerStored(AggregateEntries target, int to, AggregateEntries source, int from) {
    switch (valueType) {
      case BOOL -> offerBool(target, to, bit(source, from, first));
      case INT8 -> offerInt8(target, to, readByte(source, from, first));
      case INT16 -> offerInt16(target, to, readShort(source, from, first));
      case INT32 -> offerInt32(target, to, readInt(source, from, first));
      case INT64 -> offerInt64(target, to, readLong(source, from, first));
      case UINT8 -> offerUInt8(target, to, readByte(source, from, first));
      case UINT16 -> offerUInt16(target, to, readShort(source, from, first));
      case UINT32 -> offerUInt32(target, to, readInt(source, from, first));
      case UINT64 -> offerUInt64(target, to, readLong(source, from, first));
      case INT128, UINT128 ->
          offerInt128(
              target, to, readInt128(source, from, first, 0), readInt128(source, from, first, 8));
      case INTERVAL ->
          offerInterval(
              target, to, readInt128(source, from, first, 0), readInt128(source, from, first, 8));
      case FLOAT -> offerFloat(target, to, Float.intBitsToFloat(readInt(source, from, first)));
      case DOUBLE ->
          offerDouble(target, to, Double.longBitsToDouble(readLong(source, from, first)));
      case STRING -> {
        MemorySegment region = source.region(from);
        long view = viewAt(source, from);
        int length = region.get(NativeLayouts.LE_INT, view);
        MemorySegment data;
        long start;
        if (length <= INLINE) {
          data = region;
          start = view + 4;
        } else {
          data = source.store(from).buffer(region.get(NativeLayouts.LE_INT, view + 8));
          start = Integer.toUnsignedLong(region.get(NativeLayouts.LE_INT, view + 12));
        }
        offerBytes(target, to, data, start, length);
      }
      case INTERNAL_ID -> throw new IllegalStateException(kind + " over " + valueType);
    }
  }

  private boolean winsBool(boolean candidate, boolean stored) {
    return kind == AggregateKind.MIN
        ? ComparisonDefinitions.lessThanBool(candidate, stored)
        : ComparisonDefinitions.greaterThanBool(candidate, stored);
  }

  /** Whether a candidate comparing {@code compared} to the stored value replaces it. */
  private boolean better(int compared) {
    return kind == AggregateKind.MIN ? compared < 0 : compared > 0;
  }

  /**
   * Native {@code string_t} order of the candidate against entry {@code index}'s stored string:
   * unsigned bytes over the shared prefix, then the shorter first.
   */
  private int compareToStored(
      MemorySegment data, long start, int length, AggregateEntries entries, int index) {
    MemorySegment region = entries.region(index);
    long view = viewAt(entries, index);
    int storedLength = region.get(NativeLayouts.LE_INT, view);
    MemorySegment stored;
    long storedStart;
    if (storedLength <= INLINE) {
      stored = region;
      storedStart = view + 4;
    } else {
      stored = entries.store(index).buffer(region.get(NativeLayouts.LE_INT, view + 8));
      storedStart = Integer.toUnsignedLong(region.get(NativeLayouts.LE_INT, view + 12));
    }
    return ScalarFunctions.compareBytes(data, start, length, stored, storedStart, storedLength);
  }

  /**
   * Rewrites entry {@code index}'s view to hold {@code length} bytes of {@code data} at {@code
   * start}: inline up to 12 bytes, otherwise appended to the entry's store. Replaced out-of-line
   * bytes become garbage.
   */
  private void storeString(
      AggregateEntries entries, int index, MemorySegment data, long start, int length) {
    MemorySegment region = entries.region(index);
    long view = viewAt(entries, index);
    int previous = region.get(NativeLayouts.LE_INT, view);
    if (previous > INLINE) {
      entries.store(index).addGarbage(previous);
    }
    region.set(NativeLayouts.LE_INT, view, length);
    if (length <= INLINE) {
      region.asSlice(view + 4, INLINE).fill((byte) 0);
      MemorySegment.copy(data, start, region, view + 4, length);
      return;
    }
    long location = entries.store(index).append(data, start, length);
    MemorySegment.copy(data, start, region, view + 4, 4);
    region.set(NativeLayouts.LE_INT, view + 8, (int) (location >>> 32));
    region.set(NativeLayouts.LE_INT, view + 12, (int) location);
  }

  private long viewAt(AggregateEntries entries, int index) {
    return entries.column(index, first) + (entries.rows[index] << 4);
  }

  // ---------------------------------------------------------------------------------------------
  // State access: the column start plus the entry's row times the column width.

  private static long column(AggregateEntries entries, int index, int prefix) {
    return entries.column(index, prefix);
  }

  private static long readLong(AggregateEntries entries, int index, int prefix) {
    return entries
        .region(index)
        .get(NativeLayouts.LE_LONG, column(entries, index, prefix) + (entries.rows[index] << 3));
  }

  private static void writeLong(AggregateEntries entries, int index, int prefix, long value) {
    entries
        .region(index)
        .set(
            NativeLayouts.LE_LONG,
            column(entries, index, prefix) + (entries.rows[index] << 3),
            value);
  }

  /** The entry's {@code double} sum: the first eight bytes of its 128-bit sum slot. */
  /** Word {@code word} (0 sum, 8 compensation) of the entry's compensated sum, as a double. */
  private double readInt128Double(AggregateEntries entries, int index, int word) {
    return Double.longBitsToDouble(readInt128(entries, index, first, word));
  }

  /** The value of the entry's compensated {@code double} sum. */
  private double readSum(AggregateEntries entries, int index) {
    return AggregateDefinitions.compensatedValue(
        Double.longBitsToDouble(readInt128(entries, index, first, 0)),
        Double.longBitsToDouble(readInt128(entries, index, first, 8)));
  }

  /** Adds {@code term} to the entry's compensated {@code double} sum. */
  private void addSum(AggregateEntries entries, int index, double term) {
    addCompensatedAt(
        entries.region(index), column(entries, index, first) + (entries.rows[index] << 4), term);
  }

  /**
   * Adds {@code term} to the compensated {@code double} sum at {@code at}: the sum word, then the
   * compensation word in the upper half of the 128-bit sum column.
   */
  private static void addCompensatedAt(MemorySegment region, long at, double term) {
    double sum = Double.longBitsToDouble(region.get(NativeLayouts.LE_LONG, at));
    double compensation = Double.longBitsToDouble(region.get(NativeLayouts.LE_LONG, at + 8));
    region.set(
        NativeLayouts.LE_LONG,
        at,
        Double.doubleToRawLongBits(AggregateDefinitions.compensatedSum(sum, compensation, term)));
    region.set(
        NativeLayouts.LE_LONG,
        at + 8,
        Double.doubleToRawLongBits(
            AggregateDefinitions.compensatedCompensation(sum, compensation, term)));
  }

  /** Word {@code word} (0 low, 8 high) of the entry's value in an {@code int128} column. */
  private static long readInt128(AggregateEntries entries, int index, int prefix, int word) {
    return entries
        .region(index)
        .get(
            NativeLayouts.LE_LONG,
            column(entries, index, prefix) + (entries.rows[index] << 4) + word);
  }

  private static byte readByte(AggregateEntries entries, int index, int prefix) {
    return entries
        .region(index)
        .get(ValueLayout.JAVA_BYTE, column(entries, index, prefix) + entries.rows[index]);
  }

  private static void writeByte(AggregateEntries entries, int index, int prefix, byte value) {
    entries
        .region(index)
        .set(ValueLayout.JAVA_BYTE, column(entries, index, prefix) + entries.rows[index], value);
  }

  private static short readShort(AggregateEntries entries, int index, int prefix) {
    return entries
        .region(index)
        .get(NativeLayouts.LE_SHORT, column(entries, index, prefix) + (entries.rows[index] << 1));
  }

  private static void writeShort(AggregateEntries entries, int index, int prefix, short value) {
    entries
        .region(index)
        .set(
            NativeLayouts.LE_SHORT,
            column(entries, index, prefix) + (entries.rows[index] << 1),
            value);
  }

  private static int readInt(AggregateEntries entries, int index, int prefix) {
    return entries
        .region(index)
        .get(NativeLayouts.LE_INT, column(entries, index, prefix) + (entries.rows[index] << 2));
  }

  private static void writeInt(AggregateEntries entries, int index, int prefix, int value) {
    entries
        .region(index)
        .set(
            NativeLayouts.LE_INT,
            column(entries, index, prefix) + (entries.rows[index] << 2),
            value);
  }

  private static boolean bit(AggregateEntries entries, int index, int prefix) {
    long row = entries.rows[index];
    byte bits =
        entries
            .region(index)
            .get(ValueLayout.JAVA_BYTE, column(entries, index, prefix) + (row >>> 3));
    return ((bits >>> (row & 7)) & 1) != 0;
  }

  private static void setBit(AggregateEntries entries, int index, int prefix) {
    assignBit(entries, index, prefix, true);
  }

  /** Sets the entry's bit in the bitmap column at {@code prefix} unless it is already set. */
  private static void markSeen(AggregateEntries entries, int index, int prefix) {
    markSeenAt(entries.region(index), entries.column(index, prefix), entries.rows[index]);
  }

  /** Sets bit {@code row} of the bitmap column starting at byte {@code bits} of {@code region}. */
  private static void markSeenAt(MemorySegment region, long bits, long row) {
    long at = bits + (row >>> 3);
    int mask = 1 << (row & 7);
    int current = region.get(ValueLayout.JAVA_BYTE, at);
    if ((current & mask) == 0) {
      region.set(ValueLayout.JAVA_BYTE, at, (byte) (current | mask));
    }
  }

  private static void assignBit(AggregateEntries entries, int index, int prefix, boolean value) {
    long row = entries.rows[index];
    long at = column(entries, index, prefix) + (row >>> 3);
    MemorySegment region = entries.region(index);
    int mask = 1 << (row & 7);
    int bits = region.get(ValueLayout.JAVA_BYTE, at);
    region.set(ValueLayout.JAVA_BYTE, at, (byte) (value ? bits | mask : bits & ~mask));
  }

  /**
   * Adds {@code amount} to the {@code int64} count {@code prefix} state bytes into entry {@code
   * index}.
   *
   * @throws AggregateOverflowException when the count leaves the signed 64-bit range
   */
  private static void addCount(AggregateEntries entries, int index, int prefix, long amount) {
    addCountAt(
        entries.region(index), column(entries, index, prefix) + (entries.rows[index] << 3), amount);
  }

  /** {@link #addCount} on the count at byte {@code at} of {@code region}. */
  private static void addCountAt(MemorySegment region, long at, long amount) {
    long count = region.get(NativeLayouts.LE_LONG, at);
    if (AggregateDefinitions.addCountOverflows(count, amount)) {
      throw countOverflow(count, amount);
    }
    region.set(NativeLayouts.LE_LONG, at, AggregateDefinitions.addCount(count, amount));
  }

  /** {@code 10^38}, the magnitude a decimal {@code SUM} result stays below. */
  private static final long DECIMAL_LIMIT_LOW = Int128Math.pow10Low(Int128Math.MAX_POWER_OF_TEN);

  private static final long DECIMAL_LIMIT_HIGH = Int128Math.pow10High(Int128Math.MAX_POWER_OF_TEN);

  private static AggregateOverflowException decimalSumOverflow(int scale) {
    return new AggregateOverflowException(
        "Overflow exception: DECIMAL(38, " + scale + ") is out of range: cannot add.");
  }

  /** Built only on the failure path, so the message stays out of the inlined loops' code. */
  private static AggregateOverflowException countOverflow(long count, long amount) {
    return new AggregateOverflowException(
        "count overflow: " + count + " plus " + amount + " exceeds the signed 64-bit range");
  }

  /** The byte of entry {@code index}'s 128-bit sum, the first column, in its region. */
  private long sumAt(AggregateEntries entries, int index) {
    return column(entries, index, first) + (entries.rows[index] << 4);
  }

  /** Adds the signed {@code value} times {@code multiplicity} to the sum at byte {@code at}. */
  private static void addSignedAt(MemorySegment region, long at, long value, long multiplicity) {
    long sumLow = region.get(NativeLayouts.LE_LONG, at);
    long sumHigh = region.get(NativeLayouts.LE_LONG, at + 8);
    if (AggregateDefinitions.sumSignedOverflows(sumLow, sumHigh, value, multiplicity)) {
      throw new AggregateOverflowException(AggregateOverflowException.INT128_ADD);
    }
    region.set(
        NativeLayouts.LE_LONG,
        at,
        AggregateDefinitions.sumSignedLow(sumLow, sumHigh, value, multiplicity));
    region.set(
        NativeLayouts.LE_LONG,
        at + 8,
        AggregateDefinitions.sumSignedHigh(sumLow, sumHigh, value, multiplicity));
  }

  /** Adds the unsigned {@code value} times {@code multiplicity} to the sum at byte {@code at}. */
  private static void addUnsignedAt(MemorySegment region, long at, long value, long multiplicity) {
    long sumLow = region.get(NativeLayouts.LE_LONG, at);
    long sumHigh = region.get(NativeLayouts.LE_LONG, at + 8);
    if (AggregateDefinitions.sumUnsignedOverflows(sumLow, sumHigh, value, multiplicity)) {
      throw new AggregateOverflowException(AggregateOverflowException.UINT128_ADD);
    }
    region.set(
        NativeLayouts.LE_LONG,
        at,
        AggregateDefinitions.sumUnsignedLow(sumLow, sumHigh, value, multiplicity));
    region.set(
        NativeLayouts.LE_LONG,
        at + 8,
        AggregateDefinitions.sumUnsignedHigh(sumLow, sumHigh, value, multiplicity));
  }

  /** Adds the {@code INT128} {@code (low, high)} times {@code multiplicity} at byte {@code at}. */
  private static void addInt128At(
      MemorySegment region, long at, long low, long high, long multiplicity) {
    long sumLow = region.get(NativeLayouts.LE_LONG, at);
    long sumHigh = region.get(NativeLayouts.LE_LONG, at + 8);
    if (AggregateDefinitions.sumInt128Overflows(sumLow, sumHigh, low, high, multiplicity)) {
      throw new AggregateOverflowException(AggregateOverflowException.INT128_ADD);
    }
    region.set(
        NativeLayouts.LE_LONG,
        at,
        AggregateDefinitions.sumInt128Low(sumLow, sumHigh, low, high, multiplicity));
    region.set(
        NativeLayouts.LE_LONG,
        at + 8,
        AggregateDefinitions.sumInt128High(sumLow, sumHigh, low, high, multiplicity));
  }

  /** Adds the {@code UINT128} {@code (low, high)} times {@code multiplicity} at byte {@code at}. */
  private static void addUInt128At(
      MemorySegment region, long at, long low, long high, long multiplicity) {
    long sumLow = region.get(NativeLayouts.LE_LONG, at);
    long sumHigh = region.get(NativeLayouts.LE_LONG, at + 8);
    if (AggregateDefinitions.sumUInt128Overflows(sumLow, sumHigh, low, high, multiplicity)) {
      throw new AggregateOverflowException(AggregateOverflowException.UINT128_ADD);
    }
    region.set(
        NativeLayouts.LE_LONG,
        at,
        AggregateDefinitions.sumUInt128Low(sumLow, sumHigh, low, high, multiplicity));
    region.set(
        NativeLayouts.LE_LONG,
        at + 8,
        AggregateDefinitions.sumUInt128High(sumLow, sumHigh, low, high, multiplicity));
  }
}
