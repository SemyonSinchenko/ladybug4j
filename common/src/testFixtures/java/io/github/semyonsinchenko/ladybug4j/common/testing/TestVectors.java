package io.github.semyonsinchenko.ladybug4j.common.testing;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Test builders for vectors and selections over a batch state, filled through the checked per-row
 * setters: nullable {@code INT64}, {@code DATE} ({@code INT32}), {@code BOOL}, and {@code STRING}
 * vectors and internal-ID vectors, each with its window set to the given values. A {@code null}
 * value is a null row. Vectors are allocated at the state's capacity under the given governor and
 * scope.
 */
public final class TestVectors {

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  private TestVectors() {}

  /** A nullable {@code fixedWidth(8)} vector of the values. */
  public static ValueVector int64(
      DataChunkState state, MemoryGovernor governor, MemoryScope scope, Long... values) {
    ValueVector vector = allocate(VectorLayout.fixedWidth(8, true), state, governor, scope);
    for (int row = 0; row < values.length; row++) {
      if (values[row] == null) {
        vector.setNull(row);
      } else {
        vector.setLong(row, values[row]);
      }
    }
    vector.setBaseAndCount(0, values.length);
    return vector;
  }

  /**
   * A nullable {@code fixedWidth(4)} vector of the values, as a {@code DATE} column stores them.
   */
  public static ValueVector int32(
      DataChunkState state, MemoryGovernor governor, MemoryScope scope, Integer... values) {
    ValueVector vector = allocate(VectorLayout.fixedWidth(4, true), state, governor, scope);
    for (int row = 0; row < values.length; row++) {
      if (values[row] == null) {
        vector.setNull(row);
      } else {
        vector.setInt(row, values[row]);
      }
    }
    vector.setBaseAndCount(0, values.length);
    return vector;
  }

  /**
   * A nullable {@code fixedWidth(byteWidth)} vector of integer values given as {@code long}s and
   * stored truncated to the width, so an unsigned value keeps its bit pattern.
   */
  public static ValueVector integers(
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope,
      int byteWidth,
      Long... values) {
    ValueVector vector = allocate(VectorLayout.fixedWidth(byteWidth, true), state, governor, scope);
    for (int row = 0; row < values.length; row++) {
      if (values[row] == null) {
        vector.setNull(row);
        continue;
      }
      long value = values[row];
      switch (byteWidth) {
        case 8 -> vector.setLong(row, value);
        case 4 -> vector.setInt(row, (int) value);
        case 2 -> vector.setShort(row, (short) value);
        case 1 -> vector.setByte(row, (byte) value);
        default -> throw new IllegalArgumentException("integer width " + byteWidth);
      }
    }
    vector.setBaseAndCount(0, values.length);
    return vector;
  }

  /** A nullable bit-packed Boolean vector of the values. */
  public static ValueVector bools(
      DataChunkState state, MemoryGovernor governor, MemoryScope scope, Boolean... values) {
    ValueVector vector = allocate(VectorLayout.booleanLayout(true), state, governor, scope);
    for (int row = 0; row < values.length; row++) {
      if (values[row] == null) {
        vector.setNull(row);
      } else {
        vector.setBoolean(row, values[row]);
      }
    }
    vector.setBaseAndCount(0, values.length);
    return vector;
  }

  /** A nullable UTF-8 vector of the Java strings' UTF-8 encodings. */
  public static ValueVector strings(
      DataChunkState state, MemoryGovernor governor, MemoryScope scope, String... values) {
    byte[][] bytes = new byte[values.length][];
    for (int row = 0; row < values.length; row++) {
      bytes[row] = values[row] == null ? null : values[row].getBytes(StandardCharsets.UTF_8);
    }
    return utf8(state, governor, scope, bytes);
  }

  /** A nullable UTF-8 vector of raw byte strings; a null row stores an empty value. */
  public static ValueVector utf8(
      DataChunkState state, MemoryGovernor governor, MemoryScope scope, byte[]... values) {
    ValueVector vector = allocate(VectorLayout.utf8(true), state, governor, scope);
    for (int row = 0; row < values.length; row++) {
      vector.appendUtf8(row, values[row] == null ? new byte[0] : values[row]);
      if (values[row] == null) {
        vector.setNull(row);
      }
    }
    vector.setBaseAndCount(0, values.length);
    return vector;
  }

  /** An internal-ID vector of {@code (tableIds[i], offsets[i])}. */
  public static ValueVector ids(
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope,
      long[] tableIds,
      long[] offsets) {
    if (tableIds.length != offsets.length) {
      throw new IllegalArgumentException("table IDs and offsets differ in length");
    }
    ValueVector vector = allocate(VectorLayout.internalId(), state, governor, scope);
    for (int row = 0; row < tableIds.length; row++) {
      vector.setId(row, new InternalId(tableIds[row], offsets[row]));
    }
    vector.setBaseAndCount(0, tableIds.length);
    return vector;
  }

  /**
   * Writes out-of-range, descending offsets around unselected UTF-8 rows {@code row} and {@code row
   * + 1}: both rows then name byte ranges a kernel must never read. The rows before and after them
   * keep their values. Callers select neither row.
   */
  public static void corruptOffsets(ValueVector utf8, int row) {
    MemorySegment offsets = utf8.offsetData();
    offsets.set(INT_LE, ((long) utf8.base() + row + 1) << 2, Integer.MAX_VALUE);
  }

  /**
   * A selection of {@code positions} (strictly ascending) over rows {@code [0, domain)} in {@code
   * form}. An {@code ALL} selection requires contiguous positions.
   */
  public static SelectionVector selection(
      SelectionForm form, int[] positions, int domain, MemoryGovernor governor, MemoryScope scope) {
    return switch (form) {
      case ALL -> {
        for (int i = 1; i < positions.length; i++) {
          if (positions[i] != positions[0] + i) {
            throw new IllegalArgumentException("ALL selections need contiguous positions");
          }
        }
        yield SelectionVector.all(positions.length == 0 ? 0 : positions[0], positions.length);
      }
      case INDEXED -> SelectionVector.indexed(positions, domain, governor, scope);
      case BITMASK -> {
        long[] words = new long[(domain + 63) >>> 6];
        for (int position : positions) {
          words[position >>> 6] |= 1L << (position & 63);
        }
        yield SelectionVector.bitmask(words, positions.length, domain, governor, scope);
      }
    };
  }

  /** The selected positions in ascending order. */
  public static int[] positions(SelectionVector selection) {
    int[] out = new int[(int) selection.selectedCount()];
    int index = 0;
    for (int position = selection.nextPosition(0);
        position >= 0;
        position = selection.nextPosition(position + 1)) {
      out[index++] = position;
    }
    return out;
  }

  private static ValueVector allocate(
      VectorLayout layout, DataChunkState state, MemoryGovernor governor, MemoryScope scope) {
    return ValueVector.allocate(layout, state.capacity(), state, governor, scope);
  }
}
