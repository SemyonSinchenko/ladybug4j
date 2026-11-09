package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.kernel.BooleanDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.NullDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.StringDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Per-value implementations of the benchmark functions with native {@code v0.22.1} semantics. They
 * serve bind-time constant folding and are the semantic reference for later vectorized and
 * generated evaluation. Inputs are primitives or immutable byte constants with explicit null flags;
 * nothing is boxed.
 *
 * <p>Three-valued boolean results use {@link #FALSE}, {@link #TRUE}, and {@link #NULL}.
 */
public final class ScalarFunctions {

  public static final byte FALSE = 0;
  public static final byte TRUE = 1;
  public static final byte NULL = -1;

  private ScalarFunctions() {}

  /** A three-valued result: {@link #NULL} when an input is null, else the boolean. */
  public static byte result(boolean anyNull, boolean value) {
    return anyNull ? NULL : value ? TRUE : FALSE;
  }

  /** Comparison of two {@code INT64} values. */
  public static boolean compareInt64(ScalarImplementation operator, long left, long right) {
    return switch (operator) {
      case EQUALS -> ComparisonDefinitions.equalsInt64(left, right);
      case NOT_EQUALS -> ComparisonDefinitions.notEqualsInt64(left, right);
      case LESS_THAN -> ComparisonDefinitions.lessThanInt64(left, right);
      case LESS_THAN_EQUALS -> ComparisonDefinitions.lessThanEqualsInt64(left, right);
      case GREATER_THAN -> ComparisonDefinitions.greaterThanInt64(left, right);
      case GREATER_THAN_EQUALS -> ComparisonDefinitions.greaterThanEqualsInt64(left, right);
      case UNIMPLEMENTED,
          AND,
          NOT,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /** Comparison of two {@code DATE} day counts. */
  public static boolean compareDate(ScalarImplementation operator, int left, int right) {
    return switch (operator) {
      case EQUALS -> ComparisonDefinitions.equalsInt32(left, right);
      case NOT_EQUALS -> ComparisonDefinitions.notEqualsInt32(left, right);
      case LESS_THAN -> ComparisonDefinitions.lessThanInt32(left, right);
      case LESS_THAN_EQUALS -> ComparisonDefinitions.lessThanEqualsInt32(left, right);
      case GREATER_THAN -> ComparisonDefinitions.greaterThanInt32(left, right);
      case GREATER_THAN_EQUALS -> ComparisonDefinitions.greaterThanEqualsInt32(left, right);
      case UNIMPLEMENTED,
          AND,
          NOT,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /** Comparison of two {@code BOOL} values; native orders {@code false} before {@code true}. */
  public static boolean compareBool(ScalarImplementation operator, boolean left, boolean right) {
    return switch (operator) {
      case EQUALS -> ComparisonDefinitions.equalsBool(left, right);
      case NOT_EQUALS -> ComparisonDefinitions.notEqualsBool(left, right);
      case LESS_THAN -> ComparisonDefinitions.lessThanBool(left, right);
      case LESS_THAN_EQUALS -> ComparisonDefinitions.lessThanEqualsBool(left, right);
      case GREATER_THAN -> ComparisonDefinitions.greaterThanBool(left, right);
      case GREATER_THAN_EQUALS -> ComparisonDefinitions.greaterThanEqualsBool(left, right);
      case UNIMPLEMENTED,
          AND,
          NOT,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /**
   * Comparison of two {@code DOUBLE} values as native {@code comparison_functions.h} defines it:
   * {@code ==} and {@code >} are IEEE, so {@code -0.0 = 0.0} and NaN equals nothing; {@code <>},
   * {@code <}, and {@code <=} negate them, so a NaN operand makes {@code <>}, {@code <}, and {@code
   * <=} true and the other three false.
   */
  public static boolean compareDouble(ScalarImplementation operator, double left, double right) {
    return switch (operator) {
      case EQUALS -> left == right;
      case NOT_EQUALS -> !(left == right);
      case GREATER_THAN -> left > right;
      case GREATER_THAN_EQUALS -> left > right || left == right;
      case LESS_THAN -> !(left > right || left == right);
      case LESS_THAN_EQUALS -> !(left > right);
      case UNIMPLEMENTED,
          AND,
          NOT,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /** {@link #compareDouble} for {@code FLOAT}; widening to double changes no comparison. */
  public static boolean compareFloat(ScalarImplementation operator, float left, float right) {
    return compareDouble(operator, left, right);
  }

  /**
   * Comparison of two internal IDs, ordered by table ID, then offset (native {@code internalID_t}).
   */
  public static boolean compareInternalId(
      ScalarImplementation operator,
      long leftTableId,
      long leftOffset,
      long rightTableId,
      long rightOffset) {
    return switch (operator) {
      case EQUALS ->
          ComparisonDefinitions.equalsInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case NOT_EQUALS ->
          ComparisonDefinitions.notEqualsInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case LESS_THAN ->
          ComparisonDefinitions.lessThanInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case LESS_THAN_EQUALS ->
          ComparisonDefinitions.lessThanEqualsInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case GREATER_THAN ->
          ComparisonDefinitions.greaterThanInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case GREATER_THAN_EQUALS ->
          ComparisonDefinitions.greaterThanEqualsInternalId(
              leftTableId, leftOffset, rightTableId, rightOffset);
      case UNIMPLEMENTED,
          AND,
          NOT,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /**
   * The native {@code internalID_t} order over two ID pairs: table ID, then offset, both unsigned.
   */
  public static int compareInternalIds(
      long leftTableId, long leftOffset, long rightTableId, long rightOffset) {
    int order = Long.compareUnsigned(leftTableId, rightTableId);
    if (order == 0) {
      order = Long.compareUnsigned(leftOffset, rightOffset);
    }
    return order;
  }

  /**
   * Comparison of two byte strings: native {@code string_t} compares the shared prefix bytewise as
   * unsigned bytes, then the lengths.
   */
  public static boolean compareStrings(
      ScalarImplementation operator, Utf8Constant left, Utf8Constant right) {
    return switch (operator) {
      case EQUALS ->
          ComparisonDefinitions.equalsString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case NOT_EQUALS ->
          ComparisonDefinitions.notEqualsString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case LESS_THAN ->
          ComparisonDefinitions.lessThanString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case LESS_THAN_EQUALS ->
          ComparisonDefinitions.lessThanEqualsString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case GREATER_THAN ->
          ComparisonDefinitions.greaterThanString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case GREATER_THAN_EQUALS ->
          ComparisonDefinitions.greaterThanEqualsString(
              left.bytes(), 0, left.length(), right.bytes(), 0, right.length());
      case UNIMPLEMENTED,
          AND,
          NOT,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(operator + " is not a comparison");
    };
  }

  /** Native {@code string_t} ordering over two bounded byte ranges starting at offset zero. */
  public static int compareBytes(
      MemorySegment left, int leftLength, MemorySegment right, int rightLength) {
    return compareBytes(left, 0, leftLength, right, 0, rightLength);
  }

  /**
   * Native {@code string_t} ordering over the byte ranges {@code [leftOffset, leftOffset +
   * leftLength)} and {@code [rightOffset, rightOffset + rightLength)}: the shared prefix compares
   * as unsigned bytes, then the shorter string orders first. The segments bound every read.
   */
  public static int compareBytes(
      MemorySegment left,
      long leftOffset,
      int leftLength,
      MemorySegment right,
      long rightOffset,
      int rightLength) {
    int shared = Math.min(leftLength, rightLength);
    for (int i = 0; i < shared; i++) {
      int order =
          Integer.compare(
              Byte.toUnsignedInt(left.get(ValueLayout.JAVA_BYTE, leftOffset + i)),
              Byte.toUnsignedInt(right.get(ValueLayout.JAVA_BYTE, rightOffset + i)));
      if (order != 0) {
        return order;
      }
    }
    return Integer.compare(leftLength, rightLength);
  }

  /** Native three-valued {@code AND}: false dominates, null only when no input is false. */
  public static byte and(byte left, byte right) {
    if (left == FALSE || right == FALSE) {
      return FALSE;
    }
    if (left == NULL || right == NULL) {
      return NULL;
    }
    return BooleanDefinitions.and(true, true) ? TRUE : FALSE;
  }

  /** Native {@code Not}: null for a null operand, otherwise the negation. */
  public static byte not(byte operand) {
    if (operand == NULL) {
      return NULL;
    }
    return BooleanDefinitions.not(operand == TRUE) ? TRUE : FALSE;
  }

  /**
   * Native {@code CONTAINS} through the shared byte-string kernel; an empty needle never matches.
   */
  public static boolean contains(Utf8Constant haystack, Utf8Constant needle) {
    return StringDefinitions.contains(
        haystack.bytes(), 0, haystack.length(), needle.bytes(), 0, needle.length());
  }

  /** Native {@code IS_NOT_NULL}: never null itself. */
  public static boolean isNotNull(boolean isNull) {
    return NullDefinitions.isNotNull(!isNull);
  }
}
