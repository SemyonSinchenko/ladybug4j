package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.string.AsciiCase;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The borrowed output cursor of a structural kernel that produces one value of any query-admitted
 * layout per row, such as list extraction: it copies a source row, null included, to an output
 * position. Positions arrive in ascending order. Fixed-width, Boolean, and internal-ID values are
 * written in place; a nested value appends its descendants after placeholders for the skipped rows;
 * strings are gathered as byte ranges and appended once per batch by {@link #finish}, so the int32
 * offsets are written once per row. A writer has a fixed number of source slots, one source segment
 * each per batch, so a CASE can copy each branch's strings from that branch's own view.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}): one writer per evaluator, closed with it. The
 * per-row string ranges are primitive arrays sized once to the result capacity and accounted under
 * the governor. It holds the bound vector and source segment only until {@link #finish}. Not
 * thread-safe.
 */
public final class ValueWriter implements AutoCloseable {

  private final VectorLayout layout;
  private final NestedValues copies;
  private final MemoryGovernor governor;
  private final long[] starts;
  private final int[] lengths;
  private final int[] slots;
  private long accountedBytes;
  private byte[] computed = new byte[0];
  private int computedLength;
  private int textStart;
  private final MemorySegment[] strings;
  private ValueVector target;
  private VectorView out;
  private int next;
  private long pendingBytes;
  private long copiedBytes;
  private long copiedBits;
  private boolean closed;

  /**
   * A writer of {@code layout} values into result vectors of at most {@code capacity} rows.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException if the
   *     string ranges cannot be reserved
   */
  public ValueWriter(VectorLayout layout, int capacity, MemoryGovernor governor) {
    this(layout, capacity, 1, governor);
  }

  /**
   * A writer of {@code layout} values into result vectors of at most {@code capacity} rows, copying
   * strings from up to {@code sourceSlots} source segments per batch.
   *
   * @throws IllegalArgumentException if {@code sourceSlots} is less than 1
   * @throws io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException if the
   *     string ranges cannot be reserved
   */
  public ValueWriter(VectorLayout layout, int capacity, int sourceSlots, MemoryGovernor governor) {
    if (sourceSlots < 1) {
      throw new IllegalArgumentException("source slots " + sourceSlots + " below 1");
    }
    this.layout = layout;
    this.governor = governor;
    this.copies = layout.isNested() ? new NestedValues(layout, governor) : null;
    this.strings = new MemorySegment[sourceSlots];
    if (layout.form() == VectorLayout.Form.UTF8) {
      boolean multiple = sourceSlots > 1;
      long bytes = (long) capacity * (Long.BYTES + Integer.BYTES + (multiple ? Integer.BYTES : 0));
      governor.reserve(bytes);
      governor.commitReservation(bytes);
      this.accountedBytes = bytes;
      this.starts = new long[capacity];
      this.lengths = new int[capacity];
      this.slots = multiple ? new int[capacity] : null;
    } else {
      this.accountedBytes = 0;
      this.starts = null;
      this.lengths = null;
      this.slots = null;
    }
  }

  /** The output layout. */
  public VectorLayout layout() {
    return layout;
  }

  /** Binds the batch's result vector, reset and windowed to {@code [0, count)} at base zero. */
  public void bind(ValueVector result) {
    if (!result.layout().equals(layout) || result.base() != 0) {
      throw new IllegalArgumentException("value writer of " + layout + " bound to " + result);
    }
    target = result;
    out = result.openWriteView(0, result.count());
    java.util.Arrays.fill(strings, null);
    next = 0;
    computedLength = 0;
    pendingBytes = 0;
    copiedBytes = 0;
    copiedBits = 0;
  }

  /**
   * Marks a copied fixed-width, boolean or internal-ID value valid. A non-nullable layout, such as
   * the internal-ID column a list lambda captures, has no validity bitmap to write.
   */
  private void markValid(int position) {
    if (layout.nullable()) {
      out.setValid(position);
    }
  }

  /** Copies row {@code row} of {@code source}, a view of this layout, to {@code position}. */
  public void copy(VectorView source, int row, int position) {
    copy(0, source, row, position);
  }

  /**
   * Copies row {@code row} of {@code source}, a view of this layout, to {@code position}, its
   * strings read through source slot {@code slot}.
   */
  public void copy(int slot, VectorView source, int row, int position) {
    if (!source.isValid(row)) {
      setNull(position);
      return;
    }
    switch (layout.form()) {
      case FIXED_WIDTH -> {
        switch (layout.byteWidth()) {
          case 1 -> out.setByte(position, source.getByte(row));
          case 2 -> out.setShort(position, source.getShort(row));
          case 4 -> out.setInt(position, source.getInt(row));
          case 8 -> out.setLong(position, source.getLong(row));
          case 16 -> out.setInt128(position, source.int128Low(row), source.int128High(row));
          default -> throw new IllegalStateException("fixed width " + layout.byteWidth());
        }
        copiedBytes += layout.byteWidth();
        markValid(position);
      }
      case BOOLEAN -> {
        out.setBoolean(position, source.getBoolean(row));
        copiedBits++;
        markValid(position);
      }
      case INTERNAL_ID -> {
        out.setId(position, source.tableIdAt(row), source.offsetAt(row));
        copiedBytes += 2L * Long.BYTES;
        markValid(position);
      }
      case UTF8 -> {
        long start = source.utf8Start(row);
        copyUtf8(slot, source.data(), start, (int) (source.utf8End(row) - start), position);
      }
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> {
        fillTo(position);
        copiedBytes += copies.appendRange(source, row, 1, target, position);
        next = position + 1;
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    }
  }

  /**
   * Writes the UTF-8 bytes {@code [start, start + length)} of {@code bytes} as the valid string at
   * {@code position} of a {@code STRING} output. Every string of one batch comes from one segment,
   * such as one source view's data or a union operand's constant member names.
   */
  public void copyUtf8(MemorySegment bytes, long start, int length, int position) {
    copyUtf8(0, bytes, start, length, position);
  }

  private void copyUtf8(int slot, MemorySegment bytes, long start, int length, int position) {
    if (strings[slot] == null) {
      strings[slot] = bytes;
    } else if (strings[slot] != bytes) {
      throw new IllegalStateException("one batch copies strings from one segment per source slot");
    }
    clearRangesTo(position);
    next = position + 1;
    if (slots != null) {
      slots[position] = slot;
    }
    starts[position] = start;
    lengths[position] = length;
    pendingBytes += length;
    out.setValid(position);
  }

  /**
   * Writes the first {@code length} bytes of {@code text} as the computed valid string at {@code
   * position} of a {@code STRING} output. The bytes are copied at once into a reused buffer
   * accounted under the governor, so {@code text} may be scratch. A batch either computes its
   * strings or copies them from a source segment.
   */
  public void writeText(byte[] text, int length, int position) {
    int end = computedLength + length;
    ensureComputed(length);
    System.arraycopy(text, 0, computed, computedLength, length);
    clearRangesTo(position);
    next = position + 1;
    starts[position] = computedLength;
    lengths[position] = length;
    computedLength = end;
    pendingBytes += length;
    out.setValid(position);
  }

  /**
   * Grows the computed-string buffer under the governor to hold {@code additional} more bytes.
   *
   * @throws IllegalStateException when the batch's computed strings would pass two gibibytes
   */
  private void ensureComputed(int additional) {
    long end = (long) computedLength + additional;
    if (end > Integer.MAX_VALUE - 16) {
      // Native allows a string up to 4 GiB; one batch's computed strings share a Java array.
      throw FunctionValueException.runtime(
          "the computed strings of one batch would exceed 2147483631 bytes.");
    }
    if (end > computed.length) {
      int grown =
          (int)
              Math.min(Integer.MAX_VALUE - 16, Math.max(end, Math.max(256L, computed.length * 2L)));
      long added = (long) grown - computed.length;
      governor.reserve(added);
      governor.commitReservation(added);
      accountedBytes += added;
      computed = java.util.Arrays.copyOf(computed, grown);
    }
  }

  // Incremental computed strings: a definition appends a value's bytes between
  // beginText and endText, into the same accounted buffer writeText copies into.

  /** Starts the computed string of the next {@link #endText} at the buffer's end. */
  public void beginText() {
    textStart = computedLength;
  }

  /**
   * Makes room for {@code maxLength} more bytes of the string begun by {@link #beginText} and
   * returns the buffer to write them into, from {@link #textEnd}; {@link #commitText} then sets the
   * string's end. The buffer is valid only until the next call on this writer.
   */
  public byte[] reserveText(int maxLength) {
    ensureComputed(maxLength);
    return computed;
  }

  /** The buffer index after the last byte appended to the string begun by {@link #beginText}. */
  public int textEnd() {
    return computedLength;
  }

  /** Ends the bytes written into {@link #reserveText}'s buffer at index {@code end}. */
  public void commitText(int end) {
    computedLength = end;
  }

  /** Appends one byte to the string begun by {@link #beginText}. */
  public void appendByte(byte value) {
    ensureComputed(1);
    computed[computedLength++] = value;
  }

  /** Appends bytes {@code [start, start + length)} of {@code source}. */
  public void appendBytes(MemorySegment source, long start, int length) {
    ensureComputed(length);
    MemorySegment.copy(source, ValueLayout.JAVA_BYTE, start, computed, computedLength, length);
    computedLength += length;
  }

  /**
   * Appends bytes {@code [start, start + length)} of {@code source}, all ASCII, lower- or
   * upper-cased: one copy, then the mapping eight bytes at a time ({@link AsciiCase}).
   */
  public void appendAsciiCase(MemorySegment source, long start, int length, boolean upper) {
    ensureComputed(length);
    MemorySegment.copy(source, ValueLayout.JAVA_BYTE, start, computed, computedLength, length);
    AsciiCase.mapInPlace(computed, computedLength, computedLength + length, upper);
    computedLength += length;
  }

  /** Appends the UTF-8 encoding of the Unicode code point {@code codePoint}. */
  public void appendCodePoint(int codePoint) {
    ensureComputed(4);
    if (codePoint < 0x80) {
      computed[computedLength++] = (byte) codePoint;
    } else if (codePoint < 0x800) {
      computed[computedLength++] = (byte) (0xC0 | (codePoint >>> 6));
      computed[computedLength++] = (byte) (0x80 | (codePoint & 0x3F));
    } else if (codePoint < 0x10000) {
      computed[computedLength++] = (byte) (0xE0 | (codePoint >>> 12));
      computed[computedLength++] = (byte) (0x80 | ((codePoint >>> 6) & 0x3F));
      computed[computedLength++] = (byte) (0x80 | (codePoint & 0x3F));
    } else {
      computed[computedLength++] = (byte) (0xF0 | (codePoint >>> 18));
      computed[computedLength++] = (byte) (0x80 | ((codePoint >>> 12) & 0x3F));
      computed[computedLength++] = (byte) (0x80 | ((codePoint >>> 6) & 0x3F));
      computed[computedLength++] = (byte) (0x80 | (codePoint & 0x3F));
    }
  }

  /**
   * Appends {@code length} bytes to the string begun by {@link #beginText}, to be filled by {@link
   * #putText}.
   */
  public void extendText(int length) {
    ensureComputed(length);
    computedLength += length;
  }

  /**
   * Writes bytes {@code [start, start + length)} of {@code source} at {@code offset} of the string
   * begun by {@link #beginText}, inside bytes already appended.
   */
  public void putText(int offset, MemorySegment source, long start, int length) {
    MemorySegment.copy(source, ValueLayout.JAVA_BYTE, start, computed, textStart + offset, length);
  }

  /** Ends the string begun by {@link #beginText} as the valid value at {@code position}. */
  public void endText(int position) {
    int length = computedLength - textStart;
    clearRangesTo(position);
    next = position + 1;
    starts[position] = textStart;
    lengths[position] = length;
    pendingBytes += length;
    out.setValid(position);
  }

  /** Drops the bytes appended since {@link #beginText}, for a value that fails. */
  public void discardText() {
    computedLength = textStart;
  }

  /** Writes a valid two-byte fixed-width value, such as a union tag, at {@code position}. */
  public void setShort(int position, short value) {
    if (layout.form() != VectorLayout.Form.FIXED_WIDTH || layout.byteWidth() != Short.BYTES) {
      throw new IllegalStateException("a two-byte value needs a two-byte layout: " + layout);
    }
    out.setShort(position, value);
  }

  /** Writes a valid Boolean value, such as a list membership, at {@code position}. */
  public void setBoolean(int position, boolean value) {
    if (layout.form() != VectorLayout.Form.BOOLEAN) {
      throw new IllegalStateException("a Boolean value needs a Boolean layout: " + layout);
    }
    out.setBoolean(position, value);
  }

  /** Writes a null at {@code position}. */
  public void setNull(int position) {
    switch (layout.form()) {
      case UTF8 -> {
        clearRangesTo(position);
        next = position + 1;
        starts[position] = 0;
        lengths[position] = 0;
      }
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> {
        fillTo(position + 1);
      }
      case FIXED_WIDTH, BOOLEAN, INTERNAL_ID -> {}
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    }
    out.setNull(position);
  }

  /**
   * Completes the batch: placeholders after the last nested row, and the batch's strings with empty
   * values at every position no copy reached.
   */
  public void finish() {
    switch (layout.form()) {
      case UTF8 -> finishStrings();
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> fillTo(target.count());
      case FIXED_WIDTH, BOOLEAN, INTERNAL_ID -> {}
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    }
    target = null;
    out = null;
    java.util.Arrays.fill(strings, null);
  }

  /**
   * The bytes this writer copied since its last {@link #bind} or take: each valid value's
   * fixed-width, ID, or UTF8 bytes, Boolean values as packed bytes, and nested values as {@code
   * NestedValues} counts them. Null positions copy nothing. Resets the count.
   */
  public long takeCopiedBytes() {
    long copied = copiedBytes + ((copiedBits + 7) >>> 3);
    copiedBytes = 0;
    copiedBits = 0;
    return copied;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    target = null;
    out = null;
    java.util.Arrays.fill(strings, null);
    if (copies != null) {
      copies.close();
    }
    if (accountedBytes > 0) {
      governor.releaseAllocation(accountedBytes);
    }
  }

  /** Empty ranges for the positions {@code [next, end)} no copy reached. */
  private void clearRangesTo(int end) {
    for (int position = next; position < end; position++) {
      starts[position] = 0;
      lengths[position] = 0;
    }
  }

  private void fillTo(int end) {
    if (end > next) {
      copies.appendPlaceholders(target, next, end - next);
      next = end;
    }
  }

  /**
   * One reservation and one offset pass over the window: written positions copy their recorded
   * range, every other position is empty.
   */
  private void finishStrings() {
    int rows = target.count();
    long cursor = target.reserveUtf8(0, pendingBytes);
    MemorySegment bytes = target.dataSnapshot();
    MemorySegment ends = target.utf8AppendOffsets(rows);
    ends.set(NativeLayouts.LE_INT, 0, (int) cursor);
    for (int position = 0; position < rows; position++) {
      long length = position < next ? lengths[position] : 0;
      if (length > 0) {
        if (computedLength > 0) {
          MemorySegment.copy(
              computed, (int) starts[position], bytes, ValueLayout.JAVA_BYTE, cursor, (int) length);
        } else {
          MemorySegment source = strings[slots == null ? 0 : slots[position]];
          MemorySegment.copy(source, starts[position], bytes, cursor, length);
        }
        cursor += length;
      }
      ends.set(NativeLayouts.LE_INT, ((long) position + 1) << 2, (int) cursor);
    }
    target.commitUtf8(0, rows);
    copiedBytes += pendingBytes;
  }
}
