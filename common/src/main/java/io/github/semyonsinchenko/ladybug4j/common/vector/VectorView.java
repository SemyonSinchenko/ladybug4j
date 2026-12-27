package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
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
 * <p>Nested views carry child views prepared and validated once when the view is obtained: a read
 * view of a list has checked every offset of its rows as nonnegative, monotonic, and inside the
 * child window, and a read view of a dense union every type ID and per-member offset. List offsets
 * and union offsets address rows of the child view, whose own base locates them in the child
 * buffers. A struct child view covers the parent's rows and a fixed-list child view {@code size}
 * rows per parent row. Parent nulls mask children without rewriting them. A dense-union row is
 * valid exactly when its parent validity bit is set, so a valid union with a null active member
 * value stays valid. One view allocates one shell per schema node and nothing proportional to rows;
 * a nested parent's child-view array belongs to its vector and is refilled by the vector's next
 * view, so the child views of a nested view stay valid only until another view of the same vector
 * is taken.
 *
 * <p>Shells: a scalar batch vector (one owned by a {@link DataChunkState}) returns its own read
 * shell from every {@link ValueVector#view()} and its own write shell from every {@link
 * ValueVector#openWriteView}, refilled after the checks, so obtaining a view in steady state
 * allocates nothing. A view therefore reflects the vector's state at the latest request: a caller
 * that changes the vector's window, or requests another view of it, must not keep using an older
 * one.
 *
 * <p>Lifetime: borrow-only, for one batch. A view must not be stored beyond the batch, published to
 * another thread, or kept in generated or global state; the segments it carries are valid only
 * while the vector's leases are.
 */
public final class VectorView {

  /** Absent components: the native zero-length segment, so views expose only native segments. */
  private static final MemorySegment EMPTY = MemorySegment.NULL;

  static final VectorView[] NO_CHILDREN = new VectorView[0];

  // Not final: a batch vector refills its own shell per request.
  private int base;
  private int count;
  private MemorySegment data;
  private MemorySegment validity;
  private MemorySegment offsets;
  private MemorySegment tableIds;
  private MemorySegment idOffsets;
  private final NullTracking nulls;
  private final VectorView[] children;

  VectorView(
      int base,
      int count,
      MemorySegment data,
      MemorySegment validity,
      MemorySegment offsets,
      MemorySegment tableIds,
      MemorySegment idOffsets,
      NullTracking nulls,
      VectorView[] children) {
    this.base = base;
    this.count = count;
    this.data = data == null ? EMPTY : data;
    this.validity = validity == null ? EMPTY : validity;
    this.offsets = offsets == null ? EMPTY : offsets;
    this.tableIds = tableIds == null ? EMPTY : tableIds;
    this.idOffsets = idOffsets == null ? EMPTY : idOffsets;
    this.nulls = nulls;
    this.children = children;
  }

  /**
   * Refills this shell with a scalar vector's current window and segments; the vector calls it
   * after the checks that obtaining a view runs.
   */
  void refill(
      int base,
      int count,
      MemorySegment data,
      MemorySegment validity,
      MemorySegment offsets,
      MemorySegment tableIds,
      MemorySegment idOffsets) {
    this.base = base;
    this.count = count;
    this.data = data == null ? EMPTY : data;
    this.validity = validity == null ? EMPTY : validity;
    this.offsets = offsets == null ? EMPTY : offsets;
    this.tableIds = tableIds == null ? EMPTY : tableIds;
    this.idOffsets = idOffsets == null ? EMPTY : idOffsets;
  }

  /** The vector's physical layout. */
  public VectorLayout layout() {
    return nulls.layout;
  }

  /**
   * A read view of the same rows, buffers and child views under {@code renamed}, a {@code STRUCT}
   * or {@code DENSE_UNION} layout that differs from this view's only in its own field or member
   * names: the native comparison of two structs whose types differ only in top-level field names
   * reads both operands through one shape. Two shell objects per call; nothing is copied.
   *
   * @throws IllegalArgumentException if {@code renamed} differs in anything but top-level names
   */
  public VectorView renamed(VectorLayout renamed) {
    VectorLayout own = nulls.layout;
    if ((own.form() != VectorLayout.Form.STRUCT && own.form() != VectorLayout.Form.DENSE_UNION)
        || renamed.form() != own.form()
        || renamed.nullable() != own.nullable()
        || renamed.childCount() != own.childCount()) {
      throw new IllegalArgumentException("a view of " + own + " cannot be renamed to " + renamed);
    }
    for (int i = 0; i < own.childCount(); i++) {
      if (!renamed.child(i).equals(own.child(i))) {
        throw new IllegalArgumentException("a view of " + own + " cannot be renamed to " + renamed);
      }
    }
    return new VectorView(
        base,
        count,
        data,
        validity,
        offsets,
        tableIds,
        idOffsets,
        new NullTracking(renamed, nulls.mayHaveNulls),
        children);
  }

  /** The buffer row of view row zero. */
  public int base() {
    return base;
  }

  /** The number of rows in the view. */
  public int count() {
    return count;
  }

  /**
   * Fixed-width values, the Boolean value bitmap, UTF-8 bytes, or dense-union int8 type IDs; empty
   * for internal IDs, lists, fixed lists, and structs.
   */
  public MemorySegment data() {
    return data;
  }

  /** The Arrow-polarity validity bitmap; empty for non-nullable layouts. */
  public MemorySegment validity() {
    // The caller may write the window's bits through the raw segment.
    nulls.markWritten((long) base + count);
    return validity;
  }

  /** The bit index of view row zero inside {@link #validity()}; equal to {@link #base()}. */
  public long validityBitOffset() {
    return base;
  }

  /** UTF-8, list, or dense-union int32 offsets; empty for other layouts. */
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

  /**
   * Whether view row {@code row} is valid; reads no bit when the view has no nulls. A dense-union
   * row is valid exactly when its parent validity bit is set, so a valid union with a null active
   * member value is valid.
   */
  public boolean isValid(int row) {
    return !nulls.mayHaveNulls || Validity.isValid(validity, (long) base + row);
  }

  /**
   * The prepared view of child {@code index}: a struct field, the list child, or a union member.
   */
  public VectorView child(int index) {
    return children[index];
  }

  /** The number of child views; zero for scalar forms. */
  public int childCount() {
    return children.length;
  }

  /** The first child-view row of the list at view row {@code row}. */
  public int listStart(int row) {
    return offsets.get(NativeLayouts.LE_INT, ((long) base + row) << 2);
  }

  /** The child-view row after the last element of the list at view row {@code row}. */
  public int listEnd(int row) {
    return offsets.get(NativeLayouts.LE_INT, ((long) base + row + 1) << 2);
  }

  /**
   * Writes list offset entry {@code entry} ({@code 0 <= entry <= count()}) of a write view; the
   * producer keeps the offsets monotonic and inside the child rows it publishes.
   */
  public void setListOffset(int entry, int offset) {
    offsets.set(NativeLayouts.LE_INT, ((long) base + entry) << 2, offset);
  }

  /** The int8 type ID, the member index, of the dense-union row {@code row}. */
  public int typeId(int row) {
    return data.get(ValueLayout.JAVA_BYTE, (long) base + row);
  }

  /** The member-view row referenced by the dense-union row {@code row}. */
  public int unionOffset(int row) {
    return offsets.get(NativeLayouts.LE_INT, ((long) base + row) << 2);
  }

  /** Writes the type ID and member offset of the dense-union row {@code row} of a write view. */
  public void setUnionRow(int row, int typeId, int memberOffset) {
    long position = (long) base + row;
    data.set(ValueLayout.JAVA_BYTE, position, (byte) typeId);
    offsets.set(NativeLayouts.LE_INT, position << 2, memberOffset);
  }

  /**
   * Writes a null dense-union row: clears the parent validity bit, writes type ID zero and points
   * the offset at {@code memberZeroOffset}, a null value of member zero the writer appended first.
   * See {@link ValueVector#setNullUnionRow}.
   */
  public void setNullUnionRow(int row, int memberZeroOffset) {
    setUnionRow(row, 0, memberZeroOffset);
    setNull(row);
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
    nulls.markWritten(bit + 1);
  }

  /**
   * Sets every validity bit of the view's rows to valid, a word at a time where aligned. A producer
   * that writes rows past a batch reset's row count without writing their validity calls this
   * before publishing them; otherwise publication reports that the rows may be null.
   */
  public void fillAllValid() {
    if (nulls.layout.nullable()) {
      long end = (long) base + count;
      Validity.fillRange(validity, base, end, true);
      nulls.markValid(base, end);
      nulls.markWritten(end);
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
