package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/**
 * An Arrow-layout column view: little-endian values and a validity bitmap over the same rows, both
 * starting at element {@code offset} of their segments, so a column can be a slice at any row
 * (including one whose validity starts mid-word). The arena that allocated the segments owns them;
 * a column only borrows. {@code noNulls} is the exact batch fact the null-free flavors choose by.
 */
public final class Column {
  final Type type;
  final int scale;
  final MemorySegment data;
  final MemorySegment validity;
  final long offset;
  final int length;
  boolean noNulls;

  Column(
      Type type,
      int scale,
      MemorySegment data,
      MemorySegment validity,
      long offset,
      int length,
      boolean noNulls) {
    if (type == Type.BOOL) {
      throw new IllegalArgumentException("no BOOL columns");
    }
    long dataBytes = Math.multiplyExact(Math.addExact(offset, length), (long) type.width);
    if (offset < 0 || length < 0 || data.byteSize() < dataBytes) {
      throw new IllegalArgumentException("data segment too small for rows");
    }
    if (validity.byteSize() < validityBytes(offset + length)) {
      throw new IllegalArgumentException("validity segment too small for rows");
    }
    this.type = type;
    this.scale = scale;
    this.data = data;
    this.validity = validity;
    this.offset = offset;
    this.length = length;
    this.noNulls = noNulls;
  }

  /** A zero-filled column of {@code length} rows starting at element {@code offset}. */
  public static Column allocate(Arena arena, Type type, int scale, long offset, int length) {
    long rows = offset + length;
    MemorySegment data = arena.allocate(Math.max(8, rows * type.width), 16);
    MemorySegment validity = arena.allocate(validityBytes(rows), 8);
    return new Column(type, scale, data, validity, offset, length, true);
  }

  /** Whole 8-byte words for {@code rows} bits plus one spare word for unaligned word reads. */
  static long validityBytes(long rows) {
    return ((rows + 63) / 64 + 1) * 8;
  }

  public Type type() {
    return type;
  }

  public int scale() {
    return scale;
  }

  public int length() {
    return length;
  }

  public boolean isValid(int row) {
    return Mem.bit(validity, offset + row);
  }

  public void setValid(int row, boolean valid) {
    Mem.setBit(validity, offset + row, valid);
    if (!valid) {
      noNulls = false;
    }
  }

  public long getLong(int row) {
    return Mem.i64(data, offset + row);
  }

  public void setLong(int row, long value) {
    Mem.setI64(data, offset + row, value);
  }

  public double getDouble(int row) {
    return Mem.f64(data, offset + row);
  }

  public void setDouble(int row, double value) {
    Mem.setF64(data, offset + row, value);
  }

  public long getHigh(int row) {
    return Mem.hi128(data, offset + row);
  }

  public long getLow(int row) {
    return Mem.lo128(data, offset + row);
  }

  public void set128(int row, long high, long low) {
    Mem.set128(data, offset + row, high, low);
  }

  /** Marks every row valid, recording the no-null fact. */
  public void setAllValid() {
    for (int row = 0; row < length; row++) {
      Mem.setBit(validity, offset + row, true);
    }
    noNulls = true;
  }
}
