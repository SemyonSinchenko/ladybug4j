package io.github.semyonsinchenko.ladybug4j.function.hash;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.Int128Definitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Native key equality of Ladybug {@code v0.22.1} over position pairs, for every physical type
 * execution can hold, through the one scalar definition in {@link ComparisonDefinitions}. The
 * caller's {@link KeyEquality} decides whether two nulls are equal and whether two NaNs are; a null
 * never equals a value. Nested keys compare their floating leaves by IEEE {@code ==} under both.
 *
 * <p>Pair {@code i} compares row {@code leftPositions[i]} of {@code left} with row {@code
 * rightPositions[i]} of {@code right}; positions are little-endian int32 entries of caller-owned
 * segments, for example a probe's reusable gather scratch. Every position is checked against its
 * vector's rows once per call, before any value is read. The result of pair {@code i} is written to
 * row {@code i} of a caller-owned non-nullable Boolean view; no object is created per pair.
 *
 * <p>Lifetime: stateless utility.
 */
public final class VectorKeyEquality {

  private VectorKeyEquality() {}

  /**
   * Compares {@code pairs} key pairs and writes one Boolean per pair into {@code boolOut}.
   *
   * <p>{@code keyType} is the physical type of both keys; it selects the native equality, as {@link
   * VectorHashFunctions#computeHash} does.
   *
   * @throws IllegalArgumentException if {@code keyType} has no native key kernel here, the vectors'
   *     layouts differ or do not match {@code keyType}, the output is not a non-nullable Boolean
   *     view of at least {@code pairs} rows, a position segment is too short, or a position lies
   *     outside its vector's rows
   */
  public static void equalsAt(
      KeyType keyType,
      ValueVector left,
      MemorySegment leftPositions,
      ValueVector right,
      MemorySegment rightPositions,
      int pairs,
      KeyEquality equality,
      VectorView boolOut) {
    if (!left.layout().equals(right.layout())) {
      throw new IllegalArgumentException(
          "key layouts differ: " + left.layout() + " and " + right.layout());
    }
    VectorHashFunctions.requireKeyLayout(keyType, left.layout());
    requireBooleanOutput(boolOut, pairs);
    VectorView leftView = left.view();
    VectorView rightView = right.view();
    requirePositions(leftPositions, pairs, leftView.count(), "left");
    requirePositions(rightPositions, pairs, rightView.count(), "right");
    boolean nullsEqual = equality.nullsEqual();
    boolean grouping = equality == KeyEquality.GROUPING;
    switch (keyType) {
      case BOOL ->
          equalBools(
              leftView, leftPositions, rightView, rightPositions, pairs, nullsEqual, boolOut);
      // Integer equality is bit equality, so each width serves its signed and unsigned type.
      case INT64, UINT64 ->
          equalInt64(
              leftView, leftPositions, rightView, rightPositions, pairs, nullsEqual, boolOut);
      case INT128, UINT128 ->
          equalInt128(
              leftView, leftPositions, rightView, rightPositions, pairs, nullsEqual, boolOut);
      case INTERVAL ->
          equalIntervals(
              leftView, leftPositions, rightView, rightPositions, pairs, nullsEqual, boolOut);
      case INT32, UINT32 ->
          equalInt32(
              leftView, leftPositions, rightView, rightPositions, pairs, nullsEqual, boolOut);
      case INT16, UINT16 ->
          equalInt16(
              leftView, leftPositions, rightView, rightPositions, pairs, nullsEqual, boolOut);
      case INT8, UINT8 ->
          equalInt8(leftView, leftPositions, rightView, rightPositions, pairs, nullsEqual, boolOut);
      case DOUBLE ->
          equalDoubles(
              leftView,
              leftPositions,
              rightView,
              rightPositions,
              pairs,
              nullsEqual,
              grouping,
              boolOut);
      case FLOAT ->
          equalFloats(
              leftView,
              leftPositions,
              rightView,
              rightPositions,
              pairs,
              nullsEqual,
              grouping,
              boolOut);
      case STRING ->
          equalStrings(
              leftView, leftPositions, rightView, rightPositions, pairs, nullsEqual, boolOut);
      case INTERNAL_ID ->
          equalIds(leftView, leftPositions, rightView, rightPositions, pairs, nullsEqual, boolOut);
    }
  }

  /**
   * {@link #equalsAt(KeyType, ValueVector, MemorySegment, ValueVector, MemorySegment, int,
   * KeyEquality, VectorView)} over a complete key shape: a scalar shape compares through its {@link
   * KeyType}; a nested shape through {@code nested}, the caller's worker-local {@link NestedValues}
   * of that shape (may be {@code null} for a scalar shape). Nested nulls below the top level are
   * equal, as native's nested equality; the top-level null policy is {@code equality}'s.
   *
   * @throws IllegalArgumentException as the scalar overload, or when {@code nested} does not serve
   *     a nested {@code shape}
   */
  public static void equalsAt(
      KeyShape shape,
      NestedValues nested,
      ValueVector left,
      MemorySegment leftPositions,
      ValueVector right,
      MemorySegment rightPositions,
      int pairs,
      KeyEquality equality,
      VectorView boolOut) {
    if (!shape.nested()) {
      equalsAt(
          shape.scalar(), left, leftPositions, right, rightPositions, pairs, equality, boolOut);
      return;
    }
    VectorHashFunctions.requireNested(shape, nested);
    if (!left.layout().equals(shape.layout()) || !right.layout().equals(shape.layout())) {
      throw new IllegalArgumentException(
          "key layouts " + left.layout() + " and " + right.layout() + " are not " + shape.type());
    }
    requireBooleanOutput(boolOut, pairs);
    VectorView leftView = left.view();
    VectorView rightView = right.view();
    requirePositions(leftPositions, pairs, leftView.count(), "left");
    requirePositions(rightPositions, pairs, rightView.count(), "right");
    nested.equal(shape, leftView, leftPositions, shape, rightView, rightPositions, pairs, boolOut);
    if (equality.nullsEqual() || (!leftView.mayHaveNulls() && !rightView.mayHaveNulls())) {
      return;
    }
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      if (!leftView.isValid(l) && !rightView.isValid(r)) {
        boolOut.setBoolean(i, false);
      }
    }
  }

  private static void requireBooleanOutput(VectorView boolOut, int pairs) {
    if (boolOut.layout().form() != VectorLayout.Form.BOOLEAN || boolOut.layout().nullable()) {
      throw new IllegalArgumentException("equality output must be a non-nullable Boolean view");
    }
    if (pairs < 0 || pairs > boolOut.count()) {
      throw new IllegalArgumentException(
          pairs + " pairs do not fit the output's " + boolOut.count() + " rows");
    }
  }

  private static void requirePositions(MemorySegment positions, int pairs, int rows, String side) {
    if (positions.byteSize() < ((long) pairs << 2)) {
      throw new IllegalArgumentException(
          side + " positions hold fewer than " + pairs + " int32 entries");
    }
    for (int i = 0; i < pairs; i++) {
      int position = positions.get(NativeLayouts.LE_INT, (long) i << 2);
      if (position < 0 || position >= rows) {
        throw new IllegalArgumentException(
            side + " position " + position + " at pair " + i + " outside [0, " + rows + ")");
      }
    }
  }

  /**
   * The null outcome of a pair, or {@code -1} when both keys are valid and their values decide:
   * {@code 1} when both are null and nulls are equal, otherwise {@code 0}.
   */
  private static int nullOutcome(boolean leftNull, boolean rightNull, boolean nullsEqual) {
    if (!leftNull && !rightNull) {
      return -1;
    }
    return leftNull && rightNull && nullsEqual ? 1 : 0;
  }

  private static boolean isNull(boolean nullable, MemorySegment validity, int base, int row) {
    return nullable && !Validity.isValid(validity, (long) base + row);
  }

  private static void equalBools(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftData = left.data();
    MemorySegment rightData = right.data();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      out.setBoolean(
          i,
          outcome < 0
              ? ComparisonDefinitions.equalsBool(
                  Validity.isValid(leftData, (long) leftBase + l),
                  Validity.isValid(rightData, (long) rightBase + r))
              : outcome == 1);
    }
  }

  private static void equalInt64(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftData = left.data();
    MemorySegment rightData = right.data();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      out.setBoolean(
          i,
          outcome < 0
              ? ComparisonDefinitions.equalsInt64(
                  leftData.get(NativeLayouts.LE_LONG, ((long) leftBase + l) << 3),
                  rightData.get(NativeLayouts.LE_LONG, ((long) rightBase + r) << 3))
              : outcome == 1);
    }
  }

  /** Change 123: both words of a 128-bit key are equal. */
  private static void equalIntervals(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftData = left.data();
    MemorySegment rightData = right.data();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      long leftAt = ((long) leftBase + l) << 4;
      long rightAt = ((long) rightBase + r) << 4;
      out.setBoolean(
          i,
          outcome < 0
              ? IntervalDefinitions.equalsInterval(
                  leftData.get(NativeLayouts.LE_LONG, leftAt),
                  leftData.get(NativeLayouts.LE_LONG, leftAt + 8),
                  rightData.get(NativeLayouts.LE_LONG, rightAt),
                  rightData.get(NativeLayouts.LE_LONG, rightAt + 8))
              : outcome == 1);
    }
  }

  private static void equalInt128(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftData = left.data();
    MemorySegment rightData = right.data();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      long leftAt = ((long) leftBase + l) << 4;
      long rightAt = ((long) rightBase + r) << 4;
      out.setBoolean(
          i,
          outcome < 0
              ? Int128Definitions.equalsInt128(
                  leftData.get(NativeLayouts.LE_LONG, leftAt),
                  leftData.get(NativeLayouts.LE_LONG, leftAt + 8),
                  rightData.get(NativeLayouts.LE_LONG, rightAt),
                  rightData.get(NativeLayouts.LE_LONG, rightAt + 8))
              : outcome == 1);
    }
  }

  private static void equalInt32(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftData = left.data();
    MemorySegment rightData = right.data();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      out.setBoolean(
          i,
          outcome < 0
              ? ComparisonDefinitions.equalsInt64(
                  leftData.get(NativeLayouts.LE_INT, ((long) leftBase + l) << 2),
                  rightData.get(NativeLayouts.LE_INT, ((long) rightBase + r) << 2))
              : outcome == 1);
    }
  }

  private static void equalInt16(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftData = left.data();
    MemorySegment rightData = right.data();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      out.setBoolean(
          i,
          outcome < 0
              ? ComparisonDefinitions.equalsInt64(
                  leftData.get(NativeLayouts.LE_SHORT, ((long) leftBase + l) << 1),
                  rightData.get(NativeLayouts.LE_SHORT, ((long) rightBase + r) << 1))
              : outcome == 1);
    }
  }

  private static void equalInt8(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftData = left.data();
    MemorySegment rightData = right.data();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      out.setBoolean(
          i,
          outcome < 0
              ? ComparisonDefinitions.equalsInt64(
                  leftData.get(ValueLayout.JAVA_BYTE, (long) leftBase + l),
                  rightData.get(ValueLayout.JAVA_BYTE, (long) rightBase + r))
              : outcome == 1);
    }
  }

  private static void equalDoubles(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      boolean grouping,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftData = left.data();
    MemorySegment rightData = right.data();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      if (outcome >= 0) {
        out.setBoolean(i, outcome == 1);
        continue;
      }
      double a = leftData.get(NativeLayouts.LE_DOUBLE, ((long) leftBase + l) << 3);
      double b = rightData.get(NativeLayouts.LE_DOUBLE, ((long) rightBase + r) << 3);
      out.setBoolean(
          i,
          grouping
              ? ComparisonDefinitions.groupingEqualsDouble(a, b)
              : ComparisonDefinitions.equalsDouble(a, b));
    }
  }

  private static void equalFloats(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      boolean grouping,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftData = left.data();
    MemorySegment rightData = right.data();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      if (outcome >= 0) {
        out.setBoolean(i, outcome == 1);
        continue;
      }
      float a = leftData.get(NativeLayouts.LE_FLOAT, ((long) leftBase + l) << 2);
      float b = rightData.get(NativeLayouts.LE_FLOAT, ((long) rightBase + r) << 2);
      out.setBoolean(
          i,
          grouping
              ? ComparisonDefinitions.groupingEqualsFloat(a, b)
              : ComparisonDefinitions.equalsFloat(a, b));
    }
  }

  private static void equalStrings(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftData = left.data();
    MemorySegment rightData = right.data();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      if (outcome >= 0) {
        out.setBoolean(i, outcome == 1);
        continue;
      }
      long leftStart = left.utf8Start(l);
      long rightStart = right.utf8Start(r);
      out.setBoolean(
          i,
          ComparisonDefinitions.equalsString(
              leftData,
              leftStart,
              length(leftStart, left.utf8End(l)),
              rightData,
              rightStart,
              length(rightStart, right.utf8End(r))));
    }
  }

  private static int length(long start, long end) {
    if (end < start || end - start > Integer.MAX_VALUE) {
      throw new IllegalStateException("UTF-8 offsets [" + start + ", " + end + ") are not ordered");
    }
    return (int) (end - start);
  }

  private static void equalIds(
      VectorView left,
      MemorySegment leftPositions,
      VectorView right,
      MemorySegment rightPositions,
      int pairs,
      boolean nullsEqual,
      VectorView out) {
    boolean leftNullable = left.mayHaveNulls();
    boolean rightNullable = right.mayHaveNulls();
    MemorySegment leftValidity = left.validity();
    MemorySegment rightValidity = right.validity();
    MemorySegment leftTables = left.tableIds();
    MemorySegment rightTables = right.tableIds();
    MemorySegment leftOffsets = left.idOffsets();
    MemorySegment rightOffsets = right.idOffsets();
    int leftBase = left.base();
    int rightBase = right.base();
    for (int i = 0; i < pairs; i++) {
      int l = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int r = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      int outcome =
          nullOutcome(
              isNull(leftNullable, leftValidity, leftBase, l),
              isNull(rightNullable, rightValidity, rightBase, r),
              nullsEqual);
      long leftByte = ((long) leftBase + l) << 3;
      long rightByte = ((long) rightBase + r) << 3;
      out.setBoolean(
          i,
          outcome < 0
              ? ComparisonDefinitions.equalsInternalId(
                  leftTables.get(NativeLayouts.LE_LONG, leftByte),
                  leftOffsets.get(NativeLayouts.LE_LONG, leftByte),
                  rightTables.get(NativeLayouts.LE_LONG, rightByte),
                  rightOffsets.get(NativeLayouts.LE_LONG, rightByte))
              : outcome == 1);
    }
  }
}
