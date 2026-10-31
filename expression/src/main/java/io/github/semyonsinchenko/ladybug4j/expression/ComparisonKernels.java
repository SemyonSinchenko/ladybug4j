package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import java.lang.foreign.MemorySegment;

/**
 * The six native comparisons over {@code BOOL}, {@code INT64}, {@code DATE} ({@code INT32}), {@code
 * STRING}, and {@code INTERNAL_ID}. A null on either side gives a null result, and a null input's
 * value is never examined. Strings order as unsigned bytes with a proper prefix first; internal IDs
 * order by table ID, then offset, both unsigned; {@code false} orders before {@code true}.
 *
 * <p>The operator is chosen once: it becomes a three-bit mask of the orders it accepts (bit {@code
 * order + 1} for an order of -1, 0, or 1), so the per-row loop computes an order and shifts the
 * mask, with no per-row dispatch. Each physical type has one loop per selection form; a flat
 * operand reads its fixed row.
 */
final class ComparisonKernels implements Kernel {

  private final PhysicalTypeId type;
  private final int acceptedOrders;

  ComparisonKernels(ScalarImplementation operator, PhysicalTypeId type) {
    this.type = type;
    this.acceptedOrders =
        switch (operator) {
          case EQUALS -> 0b010;
          case NOT_EQUALS -> 0b101;
          case LESS_THAN -> 0b001;
          case LESS_THAN_EQUALS -> 0b011;
          case GREATER_THAN -> 0b100;
          case GREATER_THAN_EQUALS -> 0b110;
          case UNIMPLEMENTED, AND, IS_NOT_NULL, CONTAINS, TO_DATE, COUNT, SUM, AVG, MIN, MAX ->
              throw new IllegalArgumentException(operator + " is not a comparison");
        };
    switch (type) {
      case BOOL, INT64, INT32, STRING, INTERNAL_ID -> {}
      case ANY,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalArgumentException("no comparison kernel for " + type);
    }
  }

  @Override
  public void execute(
      Operand[] operands, SelectionVector selection, VectorView out, SourceRef source) {
    Operand left = operands[0];
    Operand right = operands[1];
    switch (type) {
      case INT64 -> compareInt64(left, right, selection, out);
      case INT32 -> compareInt32(left, right, selection, out);
      case BOOL -> compareBool(left, right, selection, out);
      case STRING -> compareString(left, right, selection, out);
      case INTERNAL_ID -> compareId(left, right, selection, out);
      case ANY,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new AssertionError(type);
    }
  }

  private void compareInt64(
      Operand left, Operand right, SelectionVector selection, VectorView out) {
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int position = selection.start(); position < end; position++) {
          compareInt64At(position, left, right, out);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          compareInt64At(positions.get(NativeLayouts.LE_INT, (long) i << 2), left, right, out);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int position = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            compareInt64At(position, left, right, out);
          }
        }
      }
    }
  }

  private void compareInt32(
      Operand left, Operand right, SelectionVector selection, VectorView out) {
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int position = selection.start(); position < end; position++) {
          compareInt32At(position, left, right, out);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          compareInt32At(positions.get(NativeLayouts.LE_INT, (long) i << 2), left, right, out);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int position = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            compareInt32At(position, left, right, out);
          }
        }
      }
    }
  }

  private void compareBool(Operand left, Operand right, SelectionVector selection, VectorView out) {
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int position = selection.start(); position < end; position++) {
          compareBoolAt(position, left, right, out);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          compareBoolAt(positions.get(NativeLayouts.LE_INT, (long) i << 2), left, right, out);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int position = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            compareBoolAt(position, left, right, out);
          }
        }
      }
    }
  }

  private void compareString(
      Operand left, Operand right, SelectionVector selection, VectorView out) {
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int position = selection.start(); position < end; position++) {
          compareStringAt(position, left, right, out);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          compareStringAt(positions.get(NativeLayouts.LE_INT, (long) i << 2), left, right, out);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int position = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            compareStringAt(position, left, right, out);
          }
        }
      }
    }
  }

  private void compareId(Operand left, Operand right, SelectionVector selection, VectorView out) {
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int position = selection.start(); position < end; position++) {
          compareIdAt(position, left, right, out);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          compareIdAt(positions.get(NativeLayouts.LE_INT, (long) i << 2), left, right, out);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int position = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            compareIdAt(position, left, right, out);
          }
        }
      }
    }
  }

  /** Writes whether the operator accepts {@code order}. */
  private void store(int position, int order, VectorView out) {
    out.setBoolean(position, (acceptedOrders >>> (Integer.signum(order) + 1) & 1) != 0);
  }

  private void compareInt64At(int position, Operand left, Operand right, VectorView out) {
    int l = left.row(position);
    int r = right.row(position);
    if (left.isNull(l) || right.isNull(r)) {
      out.setNull(position);
      return;
    }
    store(
        position,
        Long.compare(
            left.data.get(NativeLayouts.LE_LONG, ((long) left.base + l) << 3),
            right.data.get(NativeLayouts.LE_LONG, ((long) right.base + r) << 3)),
        out);
  }

  private void compareInt32At(int position, Operand left, Operand right, VectorView out) {
    int l = left.row(position);
    int r = right.row(position);
    if (left.isNull(l) || right.isNull(r)) {
      out.setNull(position);
      return;
    }
    store(
        position,
        Integer.compare(
            left.data.get(NativeLayouts.LE_INT, ((long) left.base + l) << 2),
            right.data.get(NativeLayouts.LE_INT, ((long) right.base + r) << 2)),
        out);
  }

  private void compareBoolAt(int position, Operand left, Operand right, VectorView out) {
    int l = left.row(position);
    int r = right.row(position);
    if (left.isNull(l) || right.isNull(r)) {
      out.setNull(position);
      return;
    }
    store(
        position,
        Boolean.compare(
            Validity.isValid(left.data, (long) left.base + l),
            Validity.isValid(right.data, (long) right.base + r)),
        out);
  }

  private void compareStringAt(int position, Operand left, Operand right, VectorView out) {
    int l = left.row(position);
    int r = right.row(position);
    if (left.isNull(l) || right.isNull(r)) {
      out.setNull(position);
      return;
    }
    long leftStart = left.utf8Start(l);
    long rightStart = right.utf8Start(r);
    store(
        position,
        ScalarFunctions.compareBytes(
            left.data,
            leftStart,
            left.utf8Length(l, leftStart),
            right.data,
            rightStart,
            right.utf8Length(r, rightStart)),
        out);
  }

  private void compareIdAt(int position, Operand left, Operand right, VectorView out) {
    int l = left.row(position);
    int r = right.row(position);
    if (left.isNull(l) || right.isNull(r)) {
      out.setNull(position);
      return;
    }
    int order = Long.compareUnsigned(left.view.tableIdAt(l), right.view.tableIdAt(r));
    if (order == 0) {
      order = Long.compareUnsigned(left.view.offsetAt(l), right.view.offsetAt(r));
    }
    store(position, order, out);
  }
}
