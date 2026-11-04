package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;

/**
 * The row-format owner of the internal-ID form: two {@code int64[rows]} arrays, table IDs in {@code
 * values} and node offsets in {@code offsets}, with store, load, range copy, gather copy and
 * single-value copy. The sixteen copied bytes of an internal ID are a caller constant, not a width.
 *
 * <p>Lifetime: stateless utility.
 */
public final class InternalIdValues {

  private InternalIdValues() {}

  /** Appends {@code count} internal IDs of {@code view} at {@code positions} into two arrays. */
  public static void append(
      VectorView view,
      int[] positions,
      int count,
      MemorySegment tables,
      MemorySegment offsets,
      long startRow) {
    for (int i = 0; i < count; i++) {
      long at = (startRow + i) << 3;
      tables.set(NativeLayouts.LE_LONG, at, view.tableIdAt(positions[i]));
      offsets.set(NativeLayouts.LE_LONG, at, view.offsetAt(positions[i]));
    }
  }

  /** Appends {@code count} rows of {@code in} selected by {@code rows} into the output arrays. */
  public static void appendRows(
      MemorySegment inTables,
      MemorySegment inOffsets,
      long[] rows,
      int count,
      MemorySegment tables,
      MemorySegment offsets,
      long startRow) {
    for (int i = 0; i < count; i++) {
      long from = rows[i] << 3;
      long to = (startRow + i) << 3;
      tables.set(NativeLayouts.LE_LONG, to, inTables.get(NativeLayouts.LE_LONG, from));
      offsets.set(NativeLayouts.LE_LONG, to, inOffsets.get(NativeLayouts.LE_LONG, from));
    }
  }

  /** The table ID of {@code row}. */
  public static long tableIdAt(MemorySegment tables, long row) {
    return tables.get(NativeLayouts.LE_LONG, row << 3);
  }

  /** The node offset of {@code row}. */
  public static long offsetAt(MemorySegment offsets, long row) {
    return offsets.get(NativeLayouts.LE_LONG, row << 3);
  }

  /** Copies rows {@code [start, start + count)} of the stored arrays into {@code out}. */
  public static void copyRange(
      MemorySegment tables,
      MemorySegment offsets,
      MemorySegment validity,
      long start,
      int count,
      ValueVector out) {
    VectorView view = out.openWriteView(0, count);
    for (int i = 0; i < count; i++) {
      long at = (start + i) << 3;
      view.setId(i, tables.get(NativeLayouts.LE_LONG, at), offsets.get(NativeLayouts.LE_LONG, at));
    }
    RowValidity.copyRange(validity, start, count, view);
  }

  /** Copies {@code rows[from..from + count)} of the stored arrays into {@code out}. */
  public static void gather(
      MemorySegment tables,
      MemorySegment offsets,
      MemorySegment validity,
      long[] rows,
      int from,
      int count,
      ValueVector out,
      int outRow) {
    VectorView view = out.openWriteView(outRow, outRow + count);
    for (int i = 0; i < count; i++) {
      long at = rows[from + i] << 3;
      view.setId(i, tables.get(NativeLayouts.LE_LONG, at), offsets.get(NativeLayouts.LE_LONG, at));
    }
    RowValidity.copyGather(validity, rows, from, count, view);
  }

  /** Copies an internal ID from another vector. */
  public static void copyVectorValue(VectorView source, int row, VectorView out, int position) {
    out.setId(position, source.tableIdAt(row), source.offsetAt(row));
  }

  /** Copies the internal ID of {@code row} to {@code out} at {@code position}. */
  public static void copyValue(
      MemorySegment tables, MemorySegment offsets, long row, VectorView out, int position) {
    long at = row << 3;
    out.setId(
        position, tables.get(NativeLayouts.LE_LONG, at), offsets.get(NativeLayouts.LE_LONG, at));
  }
}
