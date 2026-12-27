package io.github.semyonsinchenko.ladybug4j.storage.model;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import java.nio.charset.StandardCharsets;

/**
 * One pushed constant predicate on a column: typed comparisons against a constant value or null
 * tests, mirroring the native {@code ColumnConstantPredicate}/{@code NullPredicate} shapes of
 * {@code src/include/storage/predicate/}. Expressions stay in later stages; this stage pushes only
 * constants.
 *
 * <p>Value predicates carry their constant in the value domain of the column's statistics: the
 * signed 64-bit integer domain the stage decodes into (INT64 values, DATE day counts, the unscaled
 * value of a decimal of at most 18 digits), the IEEE double domain of {@code FLOAT} and {@code
 * DOUBLE} statistics (a {@code FLOAT} bound is stored widened), or the signed 128-bit domain of
 * {@code INT128} and wider decimal statistics. A predicate is checked only against statistics of
 * its own domain; any other range always scans. String predicates compare decoded UTF-8 bytes;
 * string statistics are never used for skipping, exactly like the native zone-map behavior for
 * string columns.
 *
 * <p>Floating checks follow the engine's IEEE comparisons, not native's zone maps: the persisted
 * bounds cover the non-NaN values only and a NaN row passes {@code <>}, so {@code <>} never skips;
 * a NaN bound or constant never skips; {@code -0.0} and {@code 0.0} compare equal.
 *
 * <p>Zone-map checks return the native two-valued result: a proven-irrelevant range skips I/O,
 * everything else scans. Bounds never claim a match — a range that cannot be proven irrelevant
 * always scans, so clean-file bounds can never drop visible rows.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public final class ColumnPredicate {

  /** The native two-valued zone-map check result ({@code ZoneMapCheckResult}). */
  public enum ZoneMapCheckResult {
    /** The statistics prove the range cannot produce a matching row. */
    SKIP_SCAN,
    /** No proof; the range must be scanned. */
    ALWAYS_SCAN;

    /** True when the range must be skipped. */
    public boolean skipScan() {
      return this == SKIP_SCAN;
    }
  }

  /** Native {@code ExpressionType} codes of the supported predicate shapes. */
  public static final int EQUALS = 10;

  public static final int NOT_EQUALS = 11;
  public static final int GREATER_THAN = 12;
  public static final int GREATER_THAN_EQUALS = 13;
  public static final int LESS_THAN = 14;
  public static final int LESS_THAN_EQUALS = 15;
  public static final int IS_NULL = 50;
  public static final int IS_NOT_NULL = 51;

  /** The value domain of a comparison constant and of the statistics it is checked against. */
  public enum Domain {
    /** Signed 64-bit integers. */
    INTEGER,
    /** IEEE doubles. */
    FLOATING,
    /** Signed 128-bit integers. */
    WIDE
  }

  private final ColumnPredicateKind kind;
  private final Domain domain;
  private final long constant;
  private final long constantHigh;
  private final double floatingConstant;
  private final byte[] stringConstant;

  private ColumnPredicate(
      ColumnPredicateKind kind,
      Domain domain,
      long constant,
      long constantHigh,
      double floatingConstant,
      byte[] stringConstant) {
    this.kind = kind;
    this.domain = domain;
    this.constant = constant;
    this.constantHigh = constantHigh;
    this.floatingConstant = floatingConstant;
    this.stringConstant = stringConstant;
  }

  /** A constant comparison predicate in the 64-bit value domain. */
  public static ColumnPredicate compare(int expressionType, long constant) {
    return new ColumnPredicate(
        comparisonKind(expressionType), Domain.INTEGER, constant, 0, 0, null);
  }

  /** A constant comparison predicate in the IEEE double domain of floating statistics. */
  public static ColumnPredicate compareFloating(int expressionType, double constant) {
    return new ColumnPredicate(
        comparisonKind(expressionType), Domain.FLOATING, 0, 0, constant, null);
  }

  /**
   * A constant comparison predicate in the signed 128-bit domain, the constant given as its low and
   * high words.
   */
  public static ColumnPredicate compareWide(int expressionType, long low, long high) {
    return new ColumnPredicate(comparisonKind(expressionType), Domain.WIDE, low, high, 0, null);
  }

  private static ColumnPredicateKind comparisonKind(int expressionType) {
    ColumnPredicateKind kind = ColumnPredicateKind.comparison(expressionType);
    if (kind == null) {
      throw new IllegalArgumentException("not a comparison expression type: " + expressionType);
    }
    return kind;
  }

  /** An {@code IS NULL} predicate. */
  public static ColumnPredicate isNull() {
    return new ColumnPredicate(ColumnPredicateKind.IS_NULL, Domain.INTEGER, 0, 0, 0, null);
  }

  /** An {@code IS NOT NULL} predicate. */
  public static ColumnPredicate isNotNull() {
    return new ColumnPredicate(ColumnPredicateKind.IS_NOT_NULL, Domain.INTEGER, 0, 0, 0, null);
  }

  /** A string equality predicate over decoded UTF-8 bytes. */
  public static ColumnPredicate stringEquals(byte[] utf8Bytes) {
    return new ColumnPredicate(
        ColumnPredicateKind.EQUALS, Domain.INTEGER, 0, 0, 0, utf8Bytes.clone());
  }

  /** A string equality predicate over a Java string, encoded at the API boundary. */
  public static ColumnPredicate stringEquals(String value) {
    return stringEquals(value.getBytes(StandardCharsets.UTF_8));
  }

  /** The native expression-type code of this predicate. */
  public int expressionType() {
    return kind.expressionType();
  }

  /** The value domain of the comparison constant. */
  public Domain domain() {
    return domain;
  }

  /**
   * The comparison constant of an integer predicate, or the low word of a 128-bit one; only
   * meaningful for comparison predicates.
   */
  public long constant() {
    return constant;
  }

  /** The high word of a 128-bit comparison constant. */
  public long constantHigh() {
    return constantHigh;
  }

  /** The comparison constant of a floating predicate. */
  public double floatingConstant() {
    return floatingConstant;
  }

  /** The UTF-8 constant bytes; only meaningful for string predicates. */
  public byte[] stringConstant() {
    return stringConstant == null ? null : stringConstant.clone();
  }

  /** Whether this predicate tests nullness. */
  public boolean isNullTest() {
    return kind.isNullTest();
  }

  /**
   * The zone-map check against one range's integer value bounds; {@code null} bounds mean the range
   * has no usable statistics, which never skips. Null tests and predicates of another domain ignore
   * value bounds.
   */
  public ZoneMapCheckResult checkZoneMap(Long min, Long max) {
    if (min == null || max == null) {
      return ZoneMapCheckResult.ALWAYS_SCAN;
    }
    return result(skipsIntegerRange(min, max));
  }

  /** The zone-map check against one range's floating value bounds, NaN when not provable. */
  public ZoneMapCheckResult checkFloatingZoneMap(double min, double max) {
    return result(skipsFloatingRange(min, max));
  }

  /** The zone-map check against one range's signed 128-bit value bounds, given as words. */
  public ZoneMapCheckResult checkWideZoneMap(long minLow, long minHigh, long maxLow, long maxHigh) {
    return result(skipsWideRange(minLow, minHigh, maxLow, maxHigh));
  }

  private static ZoneMapCheckResult result(boolean skip) {
    return skip ? ZoneMapCheckResult.SKIP_SCAN : ZoneMapCheckResult.ALWAYS_SCAN;
  }

  /** Whether the integer bounds {@code [min, max]} prove no row satisfies this predicate. */
  boolean skipsIntegerRange(long min, long max) {
    if (isNullTest() || domain != Domain.INTEGER || stringConstant != null) {
      return false;
    }
    return switch (kind) {
      case EQUALS -> !(min <= constant && constant <= max);
      case NOT_EQUALS -> constant == min && constant == max;
      case GREATER_THAN -> constant >= max;
      case GREATER_THAN_EQUALS -> constant > max;
      case LESS_THAN -> constant <= min;
      case LESS_THAN_EQUALS -> constant < min;
      case IS_NULL, IS_NOT_NULL -> false;
    };
  }

  /**
   * Whether the floating bounds {@code [min, max]} of the non-NaN values prove no row satisfies
   * this predicate under IEEE comparisons: never for {@code <>}, a NaN bound or a NaN constant.
   */
  boolean skipsFloatingRange(double min, double max) {
    double c = floatingConstant;
    if (isNullTest() || domain != Domain.FLOATING || c != c || min != min || max != max) {
      return false;
    }
    return switch (kind) {
      case EQUALS -> c < min || c > max;
      case GREATER_THAN -> c >= max;
      case GREATER_THAN_EQUALS -> c > max;
      case LESS_THAN -> c <= min;
      case LESS_THAN_EQUALS -> c < min;
      case NOT_EQUALS, IS_NULL, IS_NOT_NULL -> false;
    };
  }

  /** Whether the signed 128-bit bounds prove no row satisfies this predicate. */
  boolean skipsWideRange(long minLow, long minHigh, long maxLow, long maxHigh) {
    if (isNullTest() || domain != Domain.WIDE) {
      return false;
    }
    int toMin = compareWide(constant, constantHigh, minLow, minHigh);
    int toMax = compareWide(constant, constantHigh, maxLow, maxHigh);
    return switch (kind) {
      case EQUALS -> toMin < 0 || toMax > 0;
      case NOT_EQUALS -> toMin == 0 && toMax == 0;
      case GREATER_THAN -> toMax >= 0;
      case GREATER_THAN_EQUALS -> toMax > 0;
      case LESS_THAN -> toMin <= 0;
      case LESS_THAN_EQUALS -> toMin < 0;
      case IS_NULL, IS_NOT_NULL -> false;
    };
  }

  /** Signed 128-bit order of {@code (aLow, aHigh)} against {@code (bLow, bHigh)}. */
  private static int compareWide(long aLow, long aHigh, long bLow, long bHigh) {
    int high = Long.compare(aHigh, bHigh);
    return high != 0 ? high : Long.compareUnsigned(aLow, bLow);
  }

  /**
   * The zone-map check against one range's null statistics: {@code hasNullChunk} reports whether
   * the range carries a null side-chunk, and {@code nullConstantBit} is its constant bit when the
   * side-chunk is constant ({@code 0} no nulls, {@code 1} all null), or {@code -1} when the chunk
   * is not constant.
   */
  public ZoneMapCheckResult checkNullZoneMap(boolean hasNullChunk, int nullConstantBit) {
    if (!isNullTest()) {
      return ZoneMapCheckResult.ALWAYS_SCAN;
    }
    boolean noNullsGuaranteed = !hasNullChunk || nullConstantBit == 0;
    boolean allNullsGuaranteed = hasNullChunk && nullConstantBit == 1;
    boolean skip =
        switch (kind) {
          case IS_NULL -> noNullsGuaranteed;
          case IS_NOT_NULL -> allNullsGuaranteed;
          case EQUALS, NOT_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS, LESS_THAN, LESS_THAN_EQUALS ->
              false;
        };
    return skip ? ZoneMapCheckResult.SKIP_SCAN : ZoneMapCheckResult.ALWAYS_SCAN;
  }

  /** Stable rendering like the native {@code ColumnPredicate::toString}. */
  @Override
  public String toString() {
    String operator =
        switch (kind) {
          case EQUALS -> "=";
          case NOT_EQUALS -> "!=";
          case GREATER_THAN -> ">";
          case GREATER_THAN_EQUALS -> ">=";
          case LESS_THAN -> "<";
          case LESS_THAN_EQUALS -> "<=";
          case IS_NULL -> "IS NULL";
          case IS_NOT_NULL -> "IS NOT NULL";
        };
    if (stringConstant != null) {
      return operator + " '" + new String(stringConstant, StandardCharsets.UTF_8) + "'";
    }
    return switch (domain) {
      case INTEGER -> operator + " " + constant;
      case FLOATING -> operator + " " + floatingConstant;
      case WIDE -> operator + " " + Int128Math.toString(constant, constantHigh);
    };
  }
}
