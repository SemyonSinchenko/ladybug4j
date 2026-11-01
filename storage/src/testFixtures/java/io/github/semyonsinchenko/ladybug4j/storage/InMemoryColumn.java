package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

/**
 * One frozen in-memory property column: fixed-width and Boolean values as raw little-endian bits in
 * a {@code long[]} (signed types sign-extended, unsigned types zero-extended), strings as UTF-8
 * bytes in one {@code byte[]} with an {@code int[]} of offsets, and validity as {@code long[]} bit
 * words with bit 1 meaning valid. No boxed value survives {@link #freeze}.
 *
 * <p>{@link #write} fills output rows {@code [0, count)} through the same vector writers the native
 * column decoders use, allocating no object per row.
 */
final class InMemoryColumn {

  /** The property bodies the native node and relationship column scans decode. */
  private enum Kind {
    INT64(8, true),
    INT32(4, true),
    INT16(2, true),
    INT8(1, true),
    UINT64(8, false),
    UINT32(4, false),
    UINT16(2, false),
    UINT8(1, false),
    DOUBLE(8, true),
    FLOAT(4, true),
    DATE(4, true),
    BOOL(1, false),
    STRING(0, false);

    private final int width;
    private final boolean signed;

    Kind(int width, boolean signed) {
      this.width = width;
      this.signed = signed;
    }
  }

  private final LogicalTypeId type;
  private final Kind kind;
  private final int rows;
  private final long[] values;
  private final byte[] bytes;
  private final int[] offsets;
  private final long[] validity;
  private final boolean hasNulls;

  private InMemoryColumn(
      LogicalTypeId type,
      Kind kind,
      int rows,
      long[] values,
      byte[] bytes,
      int[] offsets,
      long[] validity,
      boolean hasNulls) {
    this.type = type;
    this.kind = kind;
    this.rows = rows;
    this.values = values;
    this.bytes = bytes;
    this.offsets = offsets;
    this.validity = validity;
    this.hasNulls = hasNulls;
  }

  /** The decoded body kind of {@code type}, or {@code null} when the native scan decodes none. */
  private static Kind kindOf(LogicalTypeId type) {
    return switch (type) {
      case INT64 -> Kind.INT64;
      case INT32 -> Kind.INT32;
      case INT16 -> Kind.INT16;
      case INT8 -> Kind.INT8;
      case UINT64 -> Kind.UINT64;
      case UINT32 -> Kind.UINT32;
      case UINT16 -> Kind.UINT16;
      case UINT8 -> Kind.UINT8;
      case DOUBLE -> Kind.DOUBLE;
      case FLOAT -> Kind.FLOAT;
      case DATE -> Kind.DATE;
      case BOOL -> Kind.BOOL;
      case STRING -> Kind.STRING;
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          SERIAL,
          INT128,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          DECIMAL,
          UINT128,
          BLOB,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          UUID,
          JSON,
          INTERNAL_ID ->
          null;
    };
  }

  /**
   * The execution layout the native column scan produces for {@code type}, or {@code null} when the
   * native node scan decodes no such property body.
   */
  static VectorLayout layoutOf(LogicalTypeId type) {
    Kind kind = kindOf(type);
    if (kind == null) {
      return null;
    }
    return switch (kind) {
      case BOOL -> VectorLayout.booleanLayout(true);
      case STRING -> VectorLayout.utf8(true);
      case INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, DOUBLE, FLOAT, DATE ->
          VectorLayout.fixedWidth(kind.width, true);
    };
  }

  /**
   * Validates and freezes {@code input}; {@code where} names the table and property for messages.
   *
   * @throws IllegalArgumentException for a value that does not fit {@code type}
   */
  static InMemoryColumn freeze(String where, LogicalTypeId type, Object[] input) {
    int rows = input.length;
    long[] validity = new long[(rows + 63) >>> 6];
    boolean hasNulls = false;
    for (int row = 0; row < rows; row++) {
      if (input[row] == null) {
        hasNulls = true;
      } else {
        validity[row >>> 6] |= 1L << row;
      }
    }
    Kind kind = kindOf(type);
    if (kind == null) {
      throw new IllegalArgumentException(
          where + ": type " + type + " is not a property type the native node scan decodes");
    }
    if (kind == Kind.STRING) {
      byte[][] encoded = new byte[rows][];
      long total = 0;
      for (int row = 0; row < rows; row++) {
        Object value = input[row];
        if (value == null) {
          continue;
        }
        if (!(value instanceof String text)) {
          throw misfit(where, row, type, value);
        }
        encoded[row] = text.getBytes(StandardCharsets.UTF_8);
        total += encoded[row].length;
      }
      if (total > Integer.MAX_VALUE) {
        throw new IllegalArgumentException(where + ": string data exceeds the int32 offset range");
      }
      byte[] bytes = new byte[(int) total];
      int[] offsets = new int[rows + 1];
      int cursor = 0;
      for (int row = 0; row < rows; row++) {
        if (encoded[row] != null) {
          System.arraycopy(encoded[row], 0, bytes, cursor, encoded[row].length);
          cursor += encoded[row].length;
        }
        offsets[row + 1] = cursor;
      }
      return new InMemoryColumn(type, kind, rows, null, bytes, offsets, validity, hasNulls);
    }
    long[] values = new long[rows];
    for (int row = 0; row < rows; row++) {
      if (input[row] != null) {
        values[row] = raw(where, row, kind, type, input[row]);
      }
    }
    return new InMemoryColumn(type, kind, rows, values, null, null, validity, hasNulls);
  }

  /** The raw bits of one non-null value, or the misfit failure. */
  private static long raw(String where, int row, Kind kind, LogicalTypeId type, Object value) {
    return switch (kind) {
      case INT64 -> integral(where, row, type, value, Long.MIN_VALUE, Long.MAX_VALUE);
      case INT32 -> integral(where, row, type, value, Integer.MIN_VALUE, Integer.MAX_VALUE);
      case INT16 -> integral(where, row, type, value, Short.MIN_VALUE, Short.MAX_VALUE);
      case INT8 -> integral(where, row, type, value, Byte.MIN_VALUE, Byte.MAX_VALUE);
      case UINT32 -> integral(where, row, type, value, 0, 0xFFFF_FFFFL);
      case UINT16 -> integral(where, row, type, value, 0, 0xFFFF);
      case UINT8 -> integral(where, row, type, value, 0, 0xFF);
      case UINT64 -> {
        if (value instanceof BigInteger big) {
          if (big.signum() < 0 || big.bitLength() > 64) {
            throw misfit(where, row, type, value);
          }
          yield big.longValue();
        }
        yield integral(where, row, type, value, 0, Long.MAX_VALUE);
      }
      case DOUBLE -> {
        if (value instanceof Double || value instanceof Float) {
          yield Double.doubleToRawLongBits(((Number) value).doubleValue());
        }
        throw misfit(where, row, type, value);
      }
      case FLOAT -> {
        if (value instanceof Float f) {
          yield Float.floatToRawIntBits(f) & 0xFFFF_FFFFL;
        }
        if (value instanceof Double d && (double) d.floatValue() == d) {
          yield Float.floatToRawIntBits(d.floatValue()) & 0xFFFF_FFFFL;
        }
        throw misfit(where, row, type, value);
      }
      case DATE -> {
        if (value instanceof LocalDate date
            && date.toEpochDay() >= Integer.MIN_VALUE
            && date.toEpochDay() <= Integer.MAX_VALUE) {
          yield date.toEpochDay();
        }
        throw misfit(where, row, type, value);
      }
      case BOOL -> {
        if (value instanceof Boolean b) {
          yield b ? 1 : 0;
        }
        throw misfit(where, row, type, value);
      }
      case STRING -> throw new IllegalStateException("strings have no raw form");
    };
  }

  private static long integral(
      String where, int row, LogicalTypeId type, Object value, long min, long max) {
    if (!(value instanceof Long
        || value instanceof Integer
        || value instanceof Short
        || value instanceof Byte)) {
      throw misfit(where, row, type, value);
    }
    long v = ((Number) value).longValue();
    if (v < min || v > max) {
      throw misfit(where, row, type, value);
    }
    return v;
  }

  private static IllegalArgumentException misfit(
      String where, int row, LogicalTypeId type, Object value) {
    return new IllegalArgumentException(
        where
            + " row "
            + row
            + ": value "
            + value
            + " ("
            + value.getClass().getSimpleName()
            + ") does not fit type "
            + type);
  }

  LogicalTypeId type() {
    return type;
  }

  int rowCount() {
    return rows;
  }

  /** Whether stored integers of this column are signed (sign-extended in {@link #rawValue}). */
  boolean signed() {
    return kind.signed;
  }

  /** Whether the column holds UTF-8 strings. */
  boolean isString() {
    return kind == Kind.STRING;
  }

  boolean isValid(int row) {
    return (validity[row >>> 6] & (1L << row)) != 0;
  }

  /** The raw bits of a fixed-width or Boolean row; zero for a null row. */
  long rawValue(int row) {
    return values[row];
  }

  /** The UTF-8 bytes of a string row: {@code [utf8Start, utf8End)} of {@link #utf8Bytes()}. */
  byte[] utf8Bytes() {
    return bytes;
  }

  int utf8Start(int row) {
    return offsets[row];
  }

  int utf8End(int row) {
    return offsets[row + 1];
  }

  /** One row as the Java value a test declared, for test-side statistics and messages. */
  Object value(int row) {
    if (!isValid(row)) {
      return null;
    }
    return switch (kind) {
      case STRING ->
          new String(bytes, offsets[row], offsets[row + 1] - offsets[row], StandardCharsets.UTF_8);
      case BOOL -> values[row] != 0;
      case DOUBLE -> Double.longBitsToDouble(values[row]);
      case FLOAT -> Float.intBitsToFloat((int) values[row]);
      case DATE -> LocalDate.ofEpochDay(values[row]);
      case INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8 -> values[row];
    };
  }

  /**
   * Writes rows {@code rows[0, count)} into output rows {@code [0, count)}: every row valid first,
   * then nulls cleared, then the values, as the native column scan does.
   */
  void write(ValueVector output, int[] rows, int count) {
    VectorView out = output.openWriteView(0, count);
    out.fillAllValid();
    if (hasNulls) {
      for (int i = 0; i < count; i++) {
        if (!isValid(rows[i])) {
          out.setNull(i);
        }
      }
    }
    switch (kind) {
      case STRING -> writeStrings(output, rows, count);
      case BOOL -> {
        for (int i = 0; i < count; i++) {
          out.setBoolean(i, values[rows[i]] != 0);
        }
      }
      case INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, DOUBLE, FLOAT, DATE -> {
        switch (kind.width) {
          case 1 -> {
            for (int i = 0; i < count; i++) {
              out.setByte(i, (byte) values[rows[i]]);
            }
          }
          case 2 -> {
            for (int i = 0; i < count; i++) {
              out.setShort(i, (short) values[rows[i]]);
            }
          }
          case 4 -> {
            for (int i = 0; i < count; i++) {
              out.setInt(i, (int) values[rows[i]]);
            }
          }
          case 8 -> {
            for (int i = 0; i < count; i++) {
              out.setLong(i, values[rows[i]]);
            }
          }
          default -> throw new IllegalStateException("unsupported fixed width " + kind.width);
        }
      }
    }
  }

  /** The native bulk UTF-8 protocol: one reservation, end offsets, one commit. */
  private void writeStrings(ValueVector output, int[] rows, int count) {
    long total = 0;
    for (int i = 0; i < count; i++) {
      total += offsets[rows[i] + 1] - offsets[rows[i]];
    }
    long cursor = output.reserveUtf8(0, total);
    // Reserve may have grown the data region, so the write view is taken after it.
    VectorView write = output.openWriteView(0, count);
    MemorySegment data = write.data();
    MemorySegment endOffsets = write.offsets();
    long base = write.base();
    for (int i = 0; i < count; i++) {
      int start = offsets[rows[i]];
      int length = offsets[rows[i] + 1] - start;
      if (length > 0) {
        MemorySegment.copy(bytes, start, data, ValueLayout.JAVA_BYTE, cursor, length);
        cursor += length;
      }
      endOffsets.set(NativeLayouts.LE_INT, (base + i + 1) << 2, (int) cursor);
    }
    output.commitUtf8(0, count);
  }
}
