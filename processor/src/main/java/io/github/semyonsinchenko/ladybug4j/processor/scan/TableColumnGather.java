package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.function.row.BooleanValues;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.function.row.InternalIdValues;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.row.Utf8Values;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.lang.foreign.MemorySegment;

/**
 * The one gather of a hash-table column — keys or payloads — into an output vector. {@link #write}
 * serves an unflat output group: column {@code column} of table row {@code refs[i]} goes to output
 * row {@code positions[i]}, for ascending positions, and the vector is reset to a window of {@code
 * window} rows, so rows outside the written positions read as valid empty values that no selection
 * reaches. {@link #writeFlat} serves a flat output group, whose selection exposes one position.
 * Both are used by the join probe and by the grouped-aggregate and DISTINCT key scan.
 *
 * <p>Build rows are hash-table entry handles; values are read straight from the table chunks'
 * off-heap columns through the value-form owners, one loop per form chosen once per call, and
 * nothing is allocated per row. The copied-byte count is the real width of each value: its storage
 * width, 16 for an internal ID, and the string bytes plus four bytes per string row. A nested
 * column gathers through the shared {@link NestedValues} operations from each chunk's prepared
 * store view, one call per run of consecutive output rows from one chunk, and counts the descendant
 * bytes they report; window rows no position reaches get structural placeholders.
 *
 * <p>Lifetime: stateless utility; a nested column's caller owns one worker-local {@link Nested}.
 */
public final class TableColumnGather {

  /** Which stored column of a chunk is gathered. */
  public enum Part {
    KEY,
    PAYLOAD
  }

  private TableColumnGather() {}

  /**
   * One worker's nested gather state of one column: the shared operations, whose traversal scratch
   * is accounted under the worker's governor, and a reusable row scratch of at most the output
   * capacity. Not thread-safe; the worker closes it.
   */
  public static final class Nested implements AutoCloseable {
    final NestedValues values;
    int[] rows = HeapScratch.emptyInts();

    private Nested(VectorLayout layout, MemoryGovernor governor) {
      this.values = new NestedValues(layout, governor);
    }

    @Override
    public void close() {
      values.close();
    }
  }

  /** The gather state a column of {@code layout} needs: {@code null} for a scalar column. */
  public static Nested nested(VectorLayout layout, MemoryGovernor governor) {
    return layout.isNested() ? new Nested(layout, governor) : null;
  }

  /**
   * Writes the column and returns the bytes copied; {@code nested} is the caller's {@link #nested}
   * state of the column, {@code null} for a scalar column.
   */
  public static long write(
      HashTable table,
      Part part,
      ValueForm form,
      int column,
      long[] refs,
      int[] positions,
      int count,
      ValueVector out,
      int window,
      Nested nested,
      MemoryMetrics metrics) {
    if (form == ValueForm.UTF8 && count > 0) {
      long copied = writeStrings(table, part, column, refs, positions, count, out);
      metrics.recordCopy(CopyReason.RESULT, copied);
      return copied;
    }
    out.resetForReuse();
    out.setBaseAndCount(0, window);
    long copied;
    if (form.nested()) {
      copied = writeNested(table, part, column, refs, positions, count, out, window, nested);
    } else if (form == ValueForm.UTF8) {
      // No match: the reset window's rows all read as empty values.
      copied = 0;
    } else {
      copied = writeFixed(table, part, form, column, refs, positions, count, out, window);
    }
    metrics.recordCopy(CopyReason.RESULT, copied);
    return copied;
  }

  /**
   * Writes column {@code column} of table row {@code ref} at output row {@code position} of a flat
   * group, declares the window {@code [0, window)}, and returns the bytes copied. Only the exposed
   * position is written: other rows keep what an earlier match or the batch reset left there, which
   * the flat selection never reaches. Fixed-width forms touch one row; a string column's window is
   * reset first, because the UTF-8 append protocol keeps every offset of the window monotonic. The
   * caller records the copied bytes, once per emitted tuple rather than per column.
   */
  public static long writeFlat(
      HashTable table,
      Part part,
      ValueForm form,
      int column,
      long ref,
      int position,
      ValueVector out,
      int window,
      Nested nested) {
    RowBuffer chunk = chunk(table, part, ref);
    long local = table.localRow(ref);
    if (form.nested()) {
      out.resetForReuse();
      out.setBaseAndCount(0, window);
      nested.values.appendPlaceholders(out, 0, position);
      nested.rows = HeapScratch.ensure(nested.rows, 1, 1);
      nested.rows[0] = (int) local;
      long copied =
          nested.values.append(chunk.nestedView(column), nested.rows, 0, 1, out, position);
      nested.values.appendPlaceholders(out, position + 1, window - position - 1);
      return copied;
    }
    boolean nullable = out.layout().nullable();
    boolean isNull = nullable && !Validity.isValid(chunk.validity(column), local);
    long copied;
    if (form == ValueForm.UTF8) {
      out.resetForBatch(window);
      out.setBaseAndCount(0, window);
      MemorySegment ends = chunk.offsets(column);
      long start = Utf8Values.start(ends, local);
      long length = Utf8Values.length(ends, local);
      out.appendUtf8(position, chunk.bytes(column), start, length);
      if (isNull) {
        out.setNull(position);
      }
      copied = length + 4;
    } else {
      out.setBaseAndCount(0, window);
      VectorView view = out.openWriteView(position, position + 1);
      if (isNull) {
        view.setNull(0);
      } else {
        if (nullable) {
          view.setValid(0);
        }
        copyValue(form, chunk, column, local, view, 0);
      }
      copied = form == ValueForm.INTERNAL_ID ? 16 : form.byteWidth();
    }
    return copied;
  }

  /**
   * Writes a null at output row {@code position} of a flat group and declares the window {@code [0,
   * window)} as {@link #writeFlat} does, so a vector no match has written yet still covers the
   * exposed position.
   */
  public static void writeFlatNull(
      ValueForm form, int position, ValueVector out, int window, Nested nested) {
    if (form.nested()) {
      out.resetForReuse();
      out.setBaseAndCount(0, window);
      nested.values.appendPlaceholders(out, 0, window);
    } else if (form == ValueForm.UTF8) {
      out.resetForBatch(window);
      out.setBaseAndCount(0, window);
    } else {
      out.setBaseAndCount(0, window);
    }
    out.setNull(position);
  }

  private static void copyValue(
      ValueForm form, RowBuffer chunk, int column, long local, VectorView view, int position) {
    switch (form) {
      case FIXED_16 ->
          FixedWidthValues.copyInt128Value(chunk.values(column), local, view, position);
      case FIXED_8 -> FixedWidthValues.copyLongValue(chunk.values(column), local, view, position);
      case FIXED_4 -> FixedWidthValues.copyIntValue(chunk.values(column), local, view, position);
      case FIXED_2 -> FixedWidthValues.copyShortValue(chunk.values(column), local, view, position);
      case FIXED_1 -> FixedWidthValues.copyByteValue(chunk.values(column), local, view, position);
      case BOOLEAN -> BooleanValues.copyValue(true, chunk.values(column), local, view, position);
      case INTERNAL_ID ->
          InternalIdValues.copyValue(
              chunk.values(column), chunk.offsets(column), local, view, position);
      case UTF8 -> throw new IllegalStateException("a string value is not fixed-width");
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalStateException("a nested value is not fixed-width");
    }
  }

  private static long writeFixed(
      HashTable table,
      Part part,
      ValueForm form,
      int column,
      long[] refs,
      int[] positions,
      int count,
      ValueVector out,
      int window) {
    // resetForReuse left every row of the window valid; only nulls are written.
    VectorView view = out.openWriteView(0, window);
    if (view.layout().nullable()) {
      writeNulls(table, part, column, refs, positions, count, view);
    }
    // One dispatch per batch: each form has its own counted loop.
    switch (form) {
      case FIXED_16 -> {
        for (int i = 0; i < count; i++) {
          RowBuffer chunk = chunk(table, part, refs[i]);
          FixedWidthValues.copyInt128Value(
              chunk.values(column), table.localRow(refs[i]), view, positions[i]);
        }
      }
      case FIXED_8 -> {
        for (int i = 0; i < count; i++) {
          RowBuffer chunk = chunk(table, part, refs[i]);
          FixedWidthValues.copyLongValue(
              chunk.values(column), table.localRow(refs[i]), view, positions[i]);
        }
      }
      case FIXED_4 -> {
        for (int i = 0; i < count; i++) {
          RowBuffer chunk = chunk(table, part, refs[i]);
          FixedWidthValues.copyIntValue(
              chunk.values(column), table.localRow(refs[i]), view, positions[i]);
        }
      }
      case FIXED_2 -> {
        for (int i = 0; i < count; i++) {
          RowBuffer chunk = chunk(table, part, refs[i]);
          FixedWidthValues.copyShortValue(
              chunk.values(column), table.localRow(refs[i]), view, positions[i]);
        }
      }
      case FIXED_1 -> {
        for (int i = 0; i < count; i++) {
          RowBuffer chunk = chunk(table, part, refs[i]);
          FixedWidthValues.copyByteValue(
              chunk.values(column), table.localRow(refs[i]), view, positions[i]);
        }
      }
      case BOOLEAN -> {
        for (int i = 0; i < count; i++) {
          RowBuffer chunk = chunk(table, part, refs[i]);
          view.setBoolean(positions[i], chunk.booleanAt(table.localRow(refs[i]), column));
        }
      }
      case INTERNAL_ID -> {
        for (int i = 0; i < count; i++) {
          RowBuffer chunk = chunk(table, part, refs[i]);
          InternalIdValues.copyValue(
              chunk.values(column),
              chunk.offsets(column),
              table.localRow(refs[i]),
              view,
              positions[i]);
        }
      }
      case UTF8 -> throw new IllegalStateException("a string value is not fixed-width");
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalStateException("a nested value is not fixed-width");
    }
    return (long) (form == ValueForm.INTERNAL_ID ? 16 : form.byteWidth()) * count;
  }

  /**
   * Writes the window's nested rows in order: each run of consecutive positions whose refs share a
   * chunk is one shared append from that chunk's store view, and every row between runs a
   * placeholder.
   */
  private static long writeNested(
      HashTable table,
      Part part,
      int column,
      long[] refs,
      int[] positions,
      int count,
      ValueVector out,
      int window,
      Nested nested) {
    NestedValues values = nested.values;
    nested.rows = HeapScratch.ensure(nested.rows, count, Math.max(count, window));
    int[] local = nested.rows;
    long copied = 0;
    int row = 0;
    int i = 0;
    while (i < count) {
      int start = positions[i];
      values.appendPlaceholders(out, row, start - row);
      RowBuffer chunk = chunk(table, part, refs[i]);
      int n = 0;
      while (i + n < count
          && positions[i + n] == start + n
          && chunk(table, part, refs[i + n]) == chunk) {
        local[n] = (int) table.localRow(refs[i + n]);
        n++;
      }
      copied += values.append(chunk.nestedView(column), local, 0, n, out, start);
      row = start + n;
      i += n;
    }
    values.appendPlaceholders(out, row, window - row);
    return copied;
  }

  /**
   * Marks the null values' output rows; a null row's value bytes are written too but stay
   * unreachable behind the validity bit.
   */
  private static void writeNulls(
      HashTable table,
      Part part,
      int column,
      long[] refs,
      int[] positions,
      int count,
      VectorView view) {
    for (int i = 0; i < count; i++) {
      RowBuffer chunk = chunk(table, part, refs[i]);
      if (!Validity.isValid(chunk.validity(column), table.localRow(refs[i]))) {
        view.setNull(positions[i]);
      }
    }
  }

  /**
   * Writes the matched UTF-8 rows and declares the window {@code [0, last matched position + 1)}.
   * When the first position is appendable (positions ascend past the previous batch's, as the
   * one-parent batches of a packed child group do), the rows below keep the previous batches'
   * values and only {@code [first, last]} is written; otherwise the vector is reset first. Either
   * way the rows between the matches become empty values and no row above the last match is
   * touched, so a batch costs its matched span, not the group's domain.
   */
  private static long writeStrings(
      HashTable table,
      Part part,
      int column,
      long[] refs,
      int[] positions,
      int count,
      ValueVector out) {
    long total = 0;
    RowBuffer last = null;
    MemorySegment ends = null;
    for (int i = 0; i < count; i++) {
      RowBuffer chunk = chunk(table, part, refs[i]);
      if (chunk != last) {
        last = chunk;
        ends = chunk.offsets(column);
      }
      total += Utf8Values.length(ends, table.localRow(refs[i]));
    }
    int from = positions[0];
    int window = positions[count - 1] + 1;
    if (!out.utf8AppendableAt(from)) {
      out.resetForReuse();
    }
    out.setBaseAndCount(0, window);
    long cursor = out.reserveUtf8(from, total);
    // The owner walks the window; every ref's chunk supplies its own bytes and validity.
    writeStringWindow(table, part, column, refs, positions, count, out, from, window, cursor);
    return total + 4L * count;
  }

  private static void writeStringWindow(
      HashTable table,
      Part part,
      int column,
      long[] refs,
      int[] positions,
      int count,
      ValueVector out,
      int from,
      int window,
      long cursor) {
    VectorView view = out.openWriteView(from, window);
    // A chunk reset leaves the bits above its row count null, and an appending gather skips the
    // vector reset, so the written span declares its own validity before the nulls are set.
    view.fillAllValid();
    MemorySegment data = view.data();
    MemorySegment endOffsets = view.offsets();
    long base = view.base() - from;
    boolean nullable = view.layout().nullable();
    // Consecutive refs mostly share a chunk: its segments are looked up once per run of refs.
    RowBuffer last = null;
    MemorySegment ends = null;
    MemorySegment bytes = null;
    MemorySegment validity = null;
    for (int next = 0; next < count; next++) {
      int position = positions[next];
      RowBuffer chunk = chunk(table, part, refs[next]);
      if (chunk != last) {
        last = chunk;
        ends = chunk.offsets(column);
        bytes = chunk.bytes(column);
        validity = nullable ? chunk.validity(column) : null;
      }
      long local = table.localRow(refs[next]);
      long start = Utf8Values.start(ends, local);
      long length = Utf8Values.length(ends, local);
      MemorySegment.copy(bytes, start, data, cursor, length);
      cursor += length;
      if (nullable && !Validity.isValid(validity, local)) {
        view.setNull(position - from);
      }
      endOffsets.set(NativeLayouts.LE_INT, (base + position + 1) << 2, (int) cursor);
    }
    // The vector writes the rows between the matches as empty values and checks the matches.
    out.commitUtf8Sparse(from, window, positions, count);
  }

  private static RowBuffer chunk(HashTable table, Part part, long ref) {
    return part == Part.KEY ? table.keys(ref) : table.payloads(ref);
  }
}
