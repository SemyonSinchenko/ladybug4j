package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The borrowed output cursor of a structural kernel producing {@code LIST} or {@code FIXED_LIST}
 * values: it writes the result vector's rows in ascending position order, appending each list's
 * elements to the end of the independent child domain, so the output always has canonical base-zero
 * monotonic int32 offsets. Rows the selection skips, before the next written row or after the last
 * one, become placeholder rows (null, with no elements or with masked fixed slots), so every offset
 * and child range of the published window stays valid.
 *
 * <p>Element movement composes the shared {@link NestedValues} copies over the output layout, so
 * nested children, strings, Booleans, and internal IDs move exactly as every other nested copy
 * does. The child domain grows geometrically under the governor; capacity reached in an earlier
 * batch is reused, so a steady-state batch inside it allocates nothing.
 *
 * <p>Protocol per batch: {@link #bind}, then for each written position in ascending order either
 * {@link #begin}, appends, and {@link #end}, or {@link #setNull}; then {@link #finish}. A failure
 * between those calls leaves the vector to the caller, which resets it, so nothing is published.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}): one writer per evaluator, closed with it. It
 * holds the bound vector only between {@link #bind} and {@link #finish}. Not thread-safe.
 */
public final class ListWriter implements AutoCloseable {

  private final VectorLayout layout;
  private final int fixedSize;
  private final NestedValues copies;
  private final MemoryGovernor governor;

  /**
   * The byte width of a flat fixed-width element of a variable-size list (1, 2, 4, 8 or 16), whose
   * single values {@link #appendValue} writes directly; 0 otherwise.
   */
  private final int elementWidth;

  private final boolean elementNullable;
  private int[] positions = new int[16];
  private long[] longs = new long[0];
  private byte[] text = new byte[0];
  private int[] textEnds = new int[0];
  private int textLength;
  private int textRows;
  private int textFirstRow;
  private long accountedBytes;
  private ValueVector target;
  private VectorView out;
  private int next;
  private int written;
  private long copiedBytes;

  /** A writer of {@code layout} values, a {@code LIST} or {@code FIXED_LIST} layout. */
  public ListWriter(VectorLayout layout, MemoryGovernor governor) {
    if (layout.form() != VectorLayout.Form.LIST && layout.form() != VectorLayout.Form.FIXED_LIST) {
      throw new IllegalArgumentException("a list writer needs a list layout: " + layout);
    }
    this.layout = layout;
    this.fixedSize = layout.form() == VectorLayout.Form.FIXED_LIST ? layout.listSize() : -1;
    this.copies = new NestedValues(layout, governor);
    this.governor = governor;
    VectorLayout element = layout.child(0);
    this.elementWidth =
        fixedSize < 0 && element.form() == VectorLayout.Form.FIXED_WIDTH ? element.byteWidth() : 0;
    this.elementNullable = element.nullable();
  }

  /** The output layout. */
  public VectorLayout layout() {
    return layout;
  }

  /** The element layout. */
  public VectorLayout elementLayout() {
    return layout.child(0);
  }

  /**
   * Binds the batch's result vector, reset and windowed to {@code [0, count)} at base zero.
   *
   * @throws IllegalArgumentException for a vector of another layout or a nonzero base
   */
  public void bind(ValueVector result) {
    if (!result.layout().equals(layout) || result.base() != 0) {
      throw new IllegalArgumentException("list writer of " + layout + " bound to " + result);
    }
    target = result;
    out = result.openWriteView(0, result.count());
    next = 0;
    written = 0;
    copiedBytes = 0;
    textLength = 0;
    textRows = 0;
  }

  /** Starts the list at {@code position}, after placeholders for every skipped row before it. */
  public void begin(int position) {
    fillTo(position);
    written = 0;
  }

  /** Appends element rows {@code [from, from + count)} of {@code list}'s element view. */
  public void appendRange(ValueAccess list, int from, int count) {
    appendElements(list.elements(), from, count);
  }

  /** Appends element rows {@code [from, from + count)} of {@code elements}. */
  public void appendElements(VectorView elements, int from, int count) {
    if (count == 0) {
      return;
    }
    if (fixedSize < 0) {
      reserve(count);
      copiedBytes += copies.appendElementRange(elements, from, count, target);
    } else {
      requireSlots(count);
      copiedBytes +=
          copies.writeElementRange(elements, from, count, target, next * fixedSize + written);
    }
    written += count;
  }

  /**
   * Appends the element rows {@code positions[0..count)} of {@code elements}; positions may come in
   * any order, as a reversal or a filter produces them.
   */
  public void appendPositions(VectorView elements, int[] positions, int count) {
    if (count == 0) {
      return;
    }
    if (fixedSize >= 0) {
      throw new IllegalStateException("positional appends produce lists, not fixed lists");
    }
    reserve(count);
    copiedBytes += copies.appendElements(elements, positions, 0, count, target);
    written += count;
  }

  /** Appends element rows {@code [from, from + count)} of {@code list} in reverse order. */
  public void appendReversed(ValueAccess list, int from, int count) {
    int[] rows = positionScratch(count);
    for (int i = 0; i < count; i++) {
      rows[i] = from + count - 1 - i;
    }
    appendPositions(list.elements(), rows, count);
  }

  /**
   * Reusable position scratch of at least {@code count} entries, valid until the next call; it
   * grows geometrically, accounted under the governor.
   */
  public int[] positionScratch(int count) {
    if (positions.length < count) {
      int size = Math.max(count, (int) Math.min(Integer.MAX_VALUE - 8L, 2L * positions.length));
      long delta = ((long) size - positions.length) * Integer.BYTES;
      governor.reserve(delta);
      governor.commitReservation(delta);
      accountedBytes += delta;
      positions = new int[size];
    }
    return positions;
  }

  /**
   * Reusable {@code long} scratch of at least {@code count} entries for the caller's per-list work,
   * valid until the next call; it grows geometrically, accounted under the governor.
   */
  public long[] longScratch(int count) {
    if (longs.length < count) {
      int size = Math.max(count, (int) Math.min(Integer.MAX_VALUE - 8L, 2L * longs.length));
      long delta = ((long) size - longs.length) * Long.BYTES;
      governor.reserve(delta);
      governor.commitReservation(delta);
      accountedBytes += delta;
      longs = new long[size];
    }
    return longs;
  }

  /**
   * Appends {@code count} valid {@code STRUCT(KEY, VALUE)} entries to a {@code MAP} output whose
   * keys are element rows {@code [keyFrom, keyFrom + count)} of {@code keys} and whose values are
   * element rows {@code [valueFrom, valueFrom + count)} of {@code values}, nulls included.
   */
  public void appendEntries(
      ValueAccess keys, int keyFrom, ValueAccess values, int valueFrom, int count) {
    if (count == 0) {
      return;
    }
    if (fixedSize >= 0 || layout.child(0).form() != VectorLayout.Form.STRUCT) {
      throw new IllegalStateException("map entries need a list of structs: " + layout);
    }
    reserve(count);
    ValueVector entries = target.child(0);
    int start = entries.count();
    int end = start + count;
    target.ensureChildCapacity(0, end);
    entries.setBaseAndCount(0, end);
    if (layout.child(0).nullable()) {
      Validity.fillRange(entries.validityForCopy(), start, end, true);
    }
    int entry = copies.childNode(0, 0);
    copiedBytes +=
        copies.writeChildRange(entry, 0, keys.elements(), keyFrom, count, entries.child(0), start);
    copiedBytes +=
        copies.writeChildRange(
            entry, 1, values.elements(), valueFrom, count, entries.child(1), start);
    written += count;
  }

  /**
   * Appends bytes {@code [start, start + length)} of {@code source} as one valid {@code STRING}
   * element. The bytes are copied into a reused buffer accounted under the governor, and the
   * batch's text elements reach the child vector at {@link #finish} with one reservation and one
   * commit, because a per-element UTF-8 append rewrites the offsets up to the child's capacity. A
   * batch that appends text appends no other elements.
   */
  public void appendText(MemorySegment source, long start, int length) {
    if (fixedSize >= 0 || layout.child(0).form() != VectorLayout.Form.UTF8) {
      throw new IllegalStateException("text elements need a list of strings: " + layout);
    }
    reserve(1);
    ValueVector values = target.child(0);
    int row = values.count();
    if (textRows == 0) {
      textFirstRow = row;
    } else if (textFirstRow + textRows != row) {
      throw new IllegalStateException("text elements mixed with other appends in one batch");
    }
    ensureText(length);
    MemorySegment.copy(source, ValueLayout.JAVA_BYTE, start, text, textLength, length);
    textLength += length;
    textEnds[textRows++] = textLength;
    target.ensureChildCapacity(0, row + 1);
    values.setBaseAndCount(0, row + 1);
    Validity.fillRange(values.validityForCopy(), row, row + 1, true);
    written++;
  }

  /** Appends row {@code row} of {@code value}'s view as one element, null included. */
  public void appendValue(ValueAccess value, int row) {
    VectorView in = value.view();
    if (elementWidth != 0
        && in.layout().form() == VectorLayout.Form.FIXED_WIDTH
        && in.layout().byteWidth() == elementWidth) {
      appendFixedValue(in, row);
      return;
    }
    appendElements(in, row, 1);
  }

  /**
   * One flat fixed-width element, as the shared nested append writes it: the value's bytes at the
   * child's end and, for a nullable element, the source row's validity.
   */
  private void appendFixedValue(VectorView in, int row) {
    reserve(1);
    ValueVector values = target.child(0);
    int at = values.count();
    target.ensureChildCapacity(0, at + 1);
    values.setBaseAndCount(0, at + 1);
    MemorySegment data = values.dataSnapshot();
    switch (elementWidth) {
      case 1 -> data.set(ValueLayout.JAVA_BYTE, at, in.getByte(row));
      case 2 -> data.set(NativeLayouts.LE_SHORT, (long) at << 1, in.getShort(row));
      case 4 -> data.set(NativeLayouts.LE_INT, (long) at << 2, in.getInt(row));
      case 8 -> data.set(NativeLayouts.LE_LONG, (long) at << 3, in.getLong(row));
      case 16 -> {
        data.set(NativeLayouts.LE_LONG, (long) at << 4, in.int128Low(row));
        data.set(NativeLayouts.LE_LONG, ((long) at << 4) + 8, in.int128High(row));
      }
      default ->
          throw new IllegalStateException("fixed-width element of " + elementWidth + " bytes");
    }
    copiedBytes += elementWidth;
    if (elementNullable) {
      MemorySegment validity = values.validityForCopy();
      if (in.isValid(row)) {
        Validity.setValid(validity, at);
      } else {
        Validity.setNull(validity, at);
        values.declareMayHaveNulls();
      }
      copiedBytes += 1;
    }
    written++;
  }

  /**
   * Appends one valid flat fixed-width element whose little-endian bytes, as many as the element
   * width, start at byte {@code at} of {@code source}.
   */
  public void appendFixed(MemorySegment source, long at) {
    if (elementWidth == 0) {
      throw new IllegalStateException("a fixed-width element needs a list of them: " + layout);
    }
    reserve(1);
    ValueVector values = target.child(0);
    int row = values.count();
    target.ensureChildCapacity(0, row + 1);
    values.setBaseAndCount(0, row + 1);
    MemorySegment.copy(source, at, values.dataSnapshot(), (long) row * elementWidth, elementWidth);
    copiedBytes += elementWidth;
    if (elementNullable) {
      Validity.setValid(values.validityForCopy(), row);
      copiedBytes += 1;
    }
    written++;
  }

  /** Appends one valid {@code BOOL} element. */
  public void appendBoolean(boolean value) {
    if (fixedSize >= 0 || layout.child(0).form() != VectorLayout.Form.BOOLEAN) {
      throw new IllegalStateException("a Boolean element needs a list of them: " + layout);
    }
    reserve(1);
    ValueVector values = target.child(0);
    int row = values.count();
    target.ensureChildCapacity(0, row + 1);
    values.setBaseAndCount(0, row + 1);
    MemorySegment data = values.dataSnapshot();
    if (value) {
      Validity.setValid(data, row);
    } else {
      Validity.setNull(data, row);
    }
    Validity.setValid(values.validityForCopy(), row);
    copiedBytes += 1;
    written++;
  }

  /**
   * Appends the {@code count} {@code INT64} elements {@code first, first + step, ...}, all valid.
   * The caller has checked that the sequence neither overflows nor exceeds the element limit.
   */
  public void appendIntegerSequence(long first, long step, int count) {
    if (count == 0) {
      return;
    }
    int width = layout.child(0).byteWidth();
    if (layout.child(0).form() != VectorLayout.Form.FIXED_WIDTH
        || (width != Long.BYTES && width != Integer.BYTES && width != Short.BYTES && width != 1)
        || fixedSize >= 0) {
      throw new IllegalStateException("an integer sequence needs an integer list: " + layout);
    }
    reserve(count);
    ValueVector values = target.child(0);
    int start = values.count();
    int end = start + count;
    target.ensureChildCapacity(0, end);
    values.setBaseAndCount(0, end);
    MemorySegment data = values.dataSnapshot();
    // Each element is the sequence value truncated to the list's width; the range count keeps
    // every value inside the element type, so the truncation is exact. One loop per width keeps
    // the width dispatch out of the element loop.
    long value = first;
    switch (width) {
      case Long.BYTES -> {
        for (int i = start; i < end; i++, value += step) {
          data.set(NativeLayouts.LE_LONG, (long) i << 3, value);
        }
      }
      case Integer.BYTES -> {
        for (int i = start; i < end; i++, value += step) {
          data.set(NativeLayouts.LE_INT, (long) i << 2, (int) value);
        }
      }
      case Short.BYTES -> {
        for (int i = start; i < end; i++, value += step) {
          data.set(NativeLayouts.LE_SHORT, (long) i << 1, (short) value);
        }
      }
      default -> {
        for (int i = start; i < end; i++, value += step) {
          data.set(java.lang.foreign.ValueLayout.JAVA_BYTE, i, (byte) value);
        }
      }
    }
    // Synthesized values, not copied data: no copied bytes.
    Validity.fillRange(values.validityForCopy(), start, end, true);
    written += count;
  }

  /** Ends the list at {@code position} as a valid value. */
  public void end(int position) {
    if (fixedSize >= 0 && written != fixedSize) {
      throw new IllegalStateException(
          "fixed list of size " + fixedSize + " ended with " + written + " elements");
    }
    if (fixedSize < 0) {
      out.setListOffset(position + 1, target.child(0).count());
    }
    out.setValid(position);
    next = position + 1;
  }

  /** Writes a null at {@code position}, after placeholders for every skipped row before it. */
  public void setNull(int position) {
    fillTo(position + 1);
    out.setNull(position);
  }

  /** Writes placeholders for the rows after the last written one; the batch is then complete. */
  public void finish() {
    fillTo(target.count());
    if (textRows > 0) {
      publishText();
    }
    target = null;
    out = null;
  }

  /**
   * The descendant bytes this writer copied since its last {@link #bind} or take, as {@code
   * NestedValues} counts them (validity, offsets, type IDs, and values); synthesized range values
   * are not copies. Resets the count.
   */
  public long takeCopiedBytes() {
    long copied = copiedBytes;
    copiedBytes = 0;
    return copied;
  }

  @Override
  public void close() {
    target = null;
    out = null;
    copies.close();
    if (accountedBytes > 0) {
      governor.releaseAllocation(accountedBytes);
      accountedBytes = 0;
    }
  }

  /** The batch's text elements into the child vector: one reservation, one offset pass. */
  private void publishText() {
    ValueVector values = target.child(0);
    long cursor = values.reserveUtf8(textFirstRow, textLength);
    MemorySegment.copy(text, 0, values.dataSnapshot(), ValueLayout.JAVA_BYTE, cursor, textLength);
    MemorySegment ends = values.offsetData();
    for (int i = 0; i < textRows; i++) {
      ends.set(
          NativeLayouts.LE_INT, ((long) textFirstRow + i + 1) << 2, (int) (cursor + textEnds[i]));
    }
    values.commitUtf8(textFirstRow, textRows);
    copiedBytes += textLength;
  }

  /**
   * Grows the text buffers under the governor for one more element of {@code length} bytes.
   *
   * @throws FunctionValueException when the batch's text elements would pass two gibibytes
   */
  private void ensureText(int length) {
    long end = (long) textLength + length;
    if (end > Integer.MAX_VALUE - 16) {
      throw FunctionValueException.runtime(
          "the computed strings of one batch would exceed 2147483631 bytes.");
    }
    if (end > text.length) {
      int grown =
          (int) Math.min(Integer.MAX_VALUE - 16, Math.max(end, Math.max(256L, text.length * 2L)));
      long delta = (long) grown - text.length;
      governor.reserve(delta);
      governor.commitReservation(delta);
      accountedBytes += delta;
      text = java.util.Arrays.copyOf(text, grown);
    }
    if (textRows == textEnds.length) {
      int grown = Math.max(16, textEnds.length * 2);
      long delta = ((long) grown - textEnds.length) * Integer.BYTES;
      governor.reserve(delta);
      governor.commitReservation(delta);
      accountedBytes += delta;
      textEnds = java.util.Arrays.copyOf(textEnds, grown);
    }
  }

  /** Placeholder rows {@code [next, end)}: null with no elements or masked fixed slots. */
  private void fillTo(int end) {
    if (end > next) {
      copies.appendPlaceholders(target, next, end - next);
      next = end;
    }
  }

  private void reserve(int count) {
    long total = (long) target.child(0).count() + count;
    if (total > Limits.MAX_VECTOR_CAPACITY) {
      throw FunctionValueException.runtime(
          "a list result of "
              + total
              + " elements in one batch exceeds the element limit "
              + Limits.MAX_VECTOR_CAPACITY
              + ".");
    }
  }

  private void requireSlots(int count) {
    if (written + count > fixedSize) {
      throw new IllegalStateException(
          "fixed list of size " + fixedSize + " given " + (written + count) + " elements");
    }
  }
}
