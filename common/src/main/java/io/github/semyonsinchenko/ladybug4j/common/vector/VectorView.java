package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A per-batch, validated view of one {@link ValueVector}: its layout, row window, and component
 * segments, obtained once through {@link ValueVector#view()} or {@link
 * ValueVector#openWriteView(int, int)}. The closed, pool-generation, and storage-bound checks run
 * when the view is obtained; the typed row helpers here perform no ownership check, so a kernel
 * loops {@code for (int row = 0; row < view.count(); row++)} over primitive accessors.
 *
 * <p>Row {@code r} of the view is buffer row {@link #base()}{@code + r}. Segments always cover the
 * whole buffers, so the helpers add the base; components the layout does not have are empty
 * segments. Validity bit {@code validityBitOffset() + r} is row {@code r}'s Arrow-polarity bit.
 * When {@link #mayHaveNulls()} is {@code false}, every validity bit of the view's rows is one, and
 * a kernel may skip validity entirely; read the flag once per batch.
 *
 * <p>UTF-8 offsets: obtaining a view checks only that the window's first and terminal offsets are
 * ordered and inside the data region. Interior offsets are not rescanned per view. Their
 * monotonicity is established where they are produced: {@link ValueVector#adoptBuffers} validates
 * every offset at import, {@link ValueVector#appendUtf8} keeps the offsets monotonic, and storage
 * decoders validate native offsets before appending. A kernel may therefore rely on {@code
 * utf8Start(r) <= utf8End(r)} for every row, and on every value lying inside the checked first and
 * terminal offsets, only as long as no one wrote the offsets segment directly.
 *
 * <p>Lifetime: borrow-only, for one batch. A view must not be stored beyond the batch, published to
 * another thread, or kept in generated or global state; the segments it carries are valid only
 * while the vector's leases are.
 */
public final class VectorView {

  private static final MemorySegment EMPTY = MemorySegment.ofArray(new byte[0]);

  private final VectorLayout layout;
  private final int base;
  private final int count;
  private final MemorySegment data;
  private final MemorySegment validity;
  private final MemorySegment offsets;
  private final MemorySegment tableIds;
  private final MemorySegment idOffsets;
  private final NullTracking nulls;

  VectorView(
      VectorLayout layout,
      int base,
      int count,
      MemorySegment data,
      MemorySegment validity,
      MemorySegment offsets,
      MemorySegment tableIds,
      MemorySegment idOffsets,
      NullTracking nulls) {
    this.layout = layout;
    this.base = base;
    this.count = count;
    this.data = data == null ? EMPTY : data;
    this.validity = validity == null ? EMPTY : validity;
    this.offsets = offsets == null ? EMPTY : offsets;
    this.tableIds = tableIds == null ? EMPTY : tableIds;
    this.idOffsets = idOffsets == null ? EMPTY : idOffsets;
    this.nulls = nulls;
  }

  /** The vector's physical layout. */
  public VectorLayout layout() {
    return layout;
  }

  /** The buffer row of view row zero. */
  public int base() {
    return base;
  }

  /** The number of rows in the view. */
  public int count() {
    return count;
  }

  /** Fixed-width values, the Boolean value bitmap, or UTF-8 bytes; empty for internal IDs. */
  public MemorySegment data() {
    return data;
  }

  /** The Arrow-polarity validity bitmap; empty for non-nullable layouts. */
  public MemorySegment validity() {
    return validity;
  }

  /** The bit index of view row zero inside {@link #validity()}; equal to {@link #base()}. */
  public long validityBitOffset() {
    return base;
  }

  /** UTF-8 int32 offsets; empty for other layouts. */
  public MemorySegment offsets() {
    return offsets;
  }

  /** Internal-ID table-ID component; empty for other layouts. */
  public MemorySegment tableIds() {
    return tableIds;
  }

  /** Internal-ID offset component; empty for other layouts. */
  public MemorySegment idOffsets() {
    return idOffsets;
  }

  /**
   * Whether any row may be null. Conservative: {@code true} does not prove a null exists, while
   * {@code false} guarantees all validity bits of the view's rows are one.
   */
  public boolean mayHaveNulls() {
    return nulls.mayHaveNulls;
  }

  /**
   * Declares that the producer may have written nulls by means other than {@link #setNull(int)},
   * for example a raw validity copy. Required before publishing such rows.
   */
  public void declareMayHaveNulls() {
    nulls.mayHaveNulls = true;
  }

  /** Whether view row {@code row} is valid; reads no bit when the view has no nulls. */
  public boolean isValid(int row) {
    return !nulls.mayHaveNulls || Validity.isValid(validity, (long) base + row);
  }

  /** Marks view row {@code row} null and sets the may-have-nulls flag. */
  public void setNull(int row) {
    Validity.setNull(validity, (long) base + row);
    nulls.mayHaveNulls = true;
  }

  /** Marks view row {@code row} valid; the flag stays conservative. */
  public void setValid(int row) {
    long bit = (long) base + row;
    Validity.setValid(validity, bit);
    nulls.markValid(bit, bit + 1);
  }

  /**
   * Sets every validity bit of the view's rows to valid, a word at a time where aligned. A producer
   * that writes rows past a batch reset's row count without writing their validity calls this
   * before publishing them; otherwise publication reports that the rows may be null.
   */
  public void fillAllValid() {
    if (layout.nullable()) {
      long end = (long) base + count;
      Validity.fillRange(validity, base, end, true);
      nulls.markValid(base, end);
    }
  }

  public byte getByte(int row) {
    return data.get(ValueLayout.JAVA_BYTE, (long) base + row);
  }

  public void setByte(int row, byte value) {
    data.set(ValueLayout.JAVA_BYTE, (long) base + row, value);
  }

  public short getShort(int row) {
    return data.get(NativeLayouts.LE_SHORT, ((long) base + row) << 1);
  }

  public void setShort(int row, short value) {
    data.set(NativeLayouts.LE_SHORT, ((long) base + row) << 1, value);
  }

  public int getInt(int row) {
    return data.get(NativeLayouts.LE_INT, ((long) base + row) << 2);
  }

  public void setInt(int row, int value) {
    data.set(NativeLayouts.LE_INT, ((long) base + row) << 2, value);
  }

  public long getLong(int row) {
    return data.get(NativeLayouts.LE_LONG, ((long) base + row) << 3);
  }

  public void setLong(int row, long value) {
    data.set(NativeLayouts.LE_LONG, ((long) base + row) << 3, value);
  }

  /** The low 64 bits of the 16-byte {@code INT128} value of view row {@code row}. */
  public long int128Low(int row) {
    return data.get(NativeLayouts.LE_LONG, ((long) base + row) << 4);
  }

  /** The high 64 bits, sign included, of the {@code INT128} value of view row {@code row}. */
  public long int128High(int row) {
    return data.get(NativeLayouts.LE_LONG, (((long) base + row) << 4) + 8);
  }

  /** Stores an {@code INT128} value as its low and high 64-bit words, low word first. */
  public void setInt128(int row, long low, long high) {
    long offset = ((long) base + row) << 4;
    data.set(NativeLayouts.LE_LONG, offset, low);
    data.set(NativeLayouts.LE_LONG, offset + 8, high);
  }

  public float getFloat(int row) {
    return data.get(NativeLayouts.LE_FLOAT, ((long) base + row) << 2);
  }

  public void setFloat(int row, float value) {
    data.set(NativeLayouts.LE_FLOAT, ((long) base + row) << 2, value);
  }

  public double getDouble(int row) {
    return data.get(NativeLayouts.LE_DOUBLE, ((long) base + row) << 3);
  }

  public void setDouble(int row, double value) {
    data.set(NativeLayouts.LE_DOUBLE, ((long) base + row) << 3, value);
  }

  /** The bit-packed Boolean value of view row {@code row}. */
  public boolean getBoolean(int row) {
    return Validity.isValid(data, (long) base + row);
  }

  /** Stores the bit-packed Boolean value of view row {@code row}. */
  public void setBoolean(int row, boolean value) {
    if (value) {
      Validity.setValid(data, (long) base + row);
    } else {
      Validity.setNull(data, (long) base + row);
    }
  }

  /** The start byte offset of the UTF-8 value of view row {@code row} inside {@link #data()}. */
  public long utf8Start(int row) {
    return offsets.get(NativeLayouts.LE_INT, ((long) base + row) << 2) & 0xFFFFFFFFL;
  }

  /** The end byte offset (exclusive) of the UTF-8 value of view row {@code row}. */
  public long utf8End(int row) {
    return offsets.get(NativeLayouts.LE_INT, ((long) base + row + 1) << 2) & 0xFFFFFFFFL;
  }

  /** The table-ID component of the internal ID at view row {@code row}. */
  public long tableIdAt(int row) {
    return tableIds.get(NativeLayouts.LE_LONG, ((long) base + row) << 3);
  }

  /** The offset component of the internal ID at view row {@code row}. */
  public long offsetAt(int row) {
    return idOffsets.get(NativeLayouts.LE_LONG, ((long) base + row) << 3);
  }

  /** Stores both struct-of-arrays components of the internal ID at view row {@code row}. */
  public void setId(int row, long tableId, long offset) {
    long byteOffset = ((long) base + row) << 3;
    tableIds.set(NativeLayouts.LE_LONG, byteOffset, tableId);
    idOffsets.set(NativeLayouts.LE_LONG, byteOffset, offset);
  }
}
