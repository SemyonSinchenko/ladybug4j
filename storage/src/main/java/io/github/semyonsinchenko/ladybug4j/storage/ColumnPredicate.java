package io.github.semyonsinchenko.ladybug4j.storage;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * One pushed constant predicate on a column: typed comparisons against a constant value or null
 * tests, mirroring the native {@code ColumnConstantPredicate}/{@code NullPredicate} shapes of
 * {@code src/include/storage/predicate/}. Expressions stay in later stages; this stage pushes only
 * constants.
 *
 * <p>Value predicates carry their constant in the signed 64-bit domain the stage decodes into
 * (INT64 values, DATE day counts, booleans as 0/1). String predicates compare decoded UTF-8 bytes;
 * string statistics are never used for skipping, exactly like the native zone-map behavior for
 * string columns.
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

  private final int expressionType;
  private final long constant;
  private final byte[] stringConstant;

  private ColumnPredicate(int expressionType, long constant, byte[] stringConstant) {
    this.expressionType = expressionType;
    this.constant = constant;
    this.stringConstant = stringConstant;
  }

  /** A constant comparison predicate in the 64-bit value domain. */
  public static ColumnPredicate compare(int expressionType, long constant) {
    switch (expressionType) {
      case EQUALS, NOT_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS, LESS_THAN, LESS_THAN_EQUALS -> {}
      default ->
          throw new IllegalArgumentException("not a comparison expression type: " + expressionType);
    }
    return new ColumnPredicate(expressionType, constant, null);
  }

  /** An {@code IS NULL} predicate. */
  public static ColumnPredicate isNull() {
    return new ColumnPredicate(IS_NULL, 0, null);
  }

  /** An {@code IS NOT NULL} predicate. */
  public static ColumnPredicate isNotNull() {
    return new ColumnPredicate(IS_NOT_NULL, 0, null);
  }

  /** A string equality predicate over decoded UTF-8 bytes. */
  public static ColumnPredicate stringEquals(byte[] utf8Bytes) {
    return new ColumnPredicate(EQUALS, 0, utf8Bytes.clone());
  }

  /** A string equality predicate over a Java string, encoded at the API boundary. */
  public static ColumnPredicate stringEquals(String value) {
    return stringEquals(value.getBytes(StandardCharsets.UTF_8));
  }

  /** The native expression-type code of this predicate. */
  public int expressionType() {
    return expressionType;
  }

  /** The comparison constant; only meaningful for comparison predicates. */
  public long constant() {
    return constant;
  }

  /** The UTF-8 constant bytes; only meaningful for string predicates. */
  public byte[] stringConstant() {
    return stringConstant == null ? null : stringConstant.clone();
  }

  /** Whether this predicate tests nullness. */
  public boolean isNullTest() {
    return expressionType == IS_NULL || expressionType == IS_NOT_NULL;
  }

  /**
   * The zone-map check against one range's value bounds; {@code null} bounds mean the range has no
   * usable statistics, which never skips. Null tests ignore value bounds.
   */
  public ZoneMapCheckResult checkZoneMap(Long min, Long max) {
    if (isNullTest() || min == null || max == null) {
      return ZoneMapCheckResult.ALWAYS_SCAN;
    }
    boolean skip =
        switch (expressionType) {
          case EQUALS -> !(min <= constant && constant <= max);
          case NOT_EQUALS -> constant == min && constant == max;
          case GREATER_THAN -> constant >= max;
          case GREATER_THAN_EQUALS -> constant > max;
          case LESS_THAN -> constant <= min;
          case LESS_THAN_EQUALS -> constant < min;
          default -> false;
        };
    return skip ? ZoneMapCheckResult.SKIP_SCAN : ZoneMapCheckResult.ALWAYS_SCAN;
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
    if (expressionType == IS_NULL && noNullsGuaranteed) {
      return ZoneMapCheckResult.SKIP_SCAN;
    }
    if (expressionType == IS_NOT_NULL && allNullsGuaranteed) {
      return ZoneMapCheckResult.SKIP_SCAN;
    }
    return ZoneMapCheckResult.ALWAYS_SCAN;
  }

  /** Whether one decoded value survives this predicate. */
  public boolean matchesValue(long value) {
    return switch (expressionType) {
      case EQUALS -> value == constant;
      case NOT_EQUALS -> value != constant;
      case GREATER_THAN -> value > constant;
      case GREATER_THAN_EQUALS -> value >= constant;
      case LESS_THAN -> value < constant;
      case LESS_THAN_EQUALS -> value <= constant;
      case IS_NULL -> false;
      case IS_NOT_NULL -> true;
      default -> throw new IllegalStateException("unsupported predicate " + expressionType);
    };
  }

  /** Whether one decoded null marker survives this predicate. */
  public boolean matchesNull() {
    return switch (expressionType) {
      case IS_NULL -> true;
      case EQUALS,
          NOT_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          IS_NOT_NULL ->
          false;
      default -> throw new IllegalStateException("unsupported predicate " + expressionType);
    };
  }

  /** Whether one decoded string value (UTF-8 bytes) survives this predicate. */
  public boolean matchesString(byte[] utf8Bytes) {
    if (stringConstant == null) {
      throw new IllegalStateException("predicate carries no string constant");
    }
    return Arrays.equals(utf8Bytes, stringConstant);
  }

  /** Stable rendering like the native {@code ColumnPredicate::toString}. */
  @Override
  public String toString() {
    String operator =
        switch (expressionType) {
          case EQUALS -> "=";
          case NOT_EQUALS -> "!=";
          case GREATER_THAN -> ">";
          case GREATER_THAN_EQUALS -> ">=";
          case LESS_THAN -> "<";
          case LESS_THAN_EQUALS -> "<=";
          case IS_NULL -> "IS NULL";
          case IS_NOT_NULL -> "IS NOT NULL";
          default -> "EXPR<" + expressionType + ">";
        };
    if (stringConstant != null) {
      return operator + " '" + new String(stringConstant, StandardCharsets.UTF_8) + "'";
    }
    return operator + " " + constant;
  }
}
