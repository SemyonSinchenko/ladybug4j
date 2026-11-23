package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

/**
 * One frozen in-memory property column: fixed-width and Boolean values as raw little-endian bits in
 * a {@code long[]} (signed types sign-extended, unsigned types zero-extended), strings as UTF-8
 * bytes in one {@code byte[]} with an {@code int[]} of offsets, and validity as {@code long[]} bit
 * words with bit 1 meaning valid. No boxed value survives {@link #freeze}.
 *
 * <p>{@link #write} fills output rows {@code [0, count)} through the same vector writers the native
 * column decoders use, allocating no object per row.
 *
 * <p>A nested column ({@code LIST}, {@code ARRAY}, {@code STRUCT}, {@code MAP}, {@code UNION} of
 * its complete parameterized type) is frozen by {@link #freezeNested} into one native child-domain
 * store of the type's execution layout, row {@code r} holding node offset {@code r}; the input
 * objects are not retained. Scans copy selected store rows into their output vectors with the
 * shared {@link NestedValues} operations. Lifetime: the store belongs to the governor and scope of
 * its {@link InMemoryTables} and is released by {@link #close()}.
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
    /** Change 123: two words per row, the high word in {@code highs}. */
    INT128(16, true),
    UINT128(16, false),
    /** Change 144: the stored words, months and days in {@code values}, micros in {@code highs}. */
    INTERVAL(16, false),
    DOUBLE(8, true),
    FLOAT(4, true),
    DATE(4, true),
    BOOL(1, false),
    STRING(0, false),
    NESTED(0, false);

    private final int width;
    private final boolean signed;

    Kind(int width, boolean signed) {
      this.width = width;
      this.signed = signed;
    }
  }

  private final LogicalTypeId type;
  // The complete type of a decimal column, whose kind is its physical integer width; else null.
  private final LogicalType decimalType;
  private final Kind kind;
  private final int rows;
  private final long[] values;
  // The high words of a 16-byte column; null for the others.
  private final long[] highs;
  private final byte[] bytes;
  private final int[] offsets;
  private final long[] validity;
  private final boolean hasNulls;
  private final LogicalType nestedType;
  private final VectorLayout nestedLayout;
  private final ValueVector store;
  // The governor of the nested store; scans account their traversal scratch under it.
  private final MemoryGovernor storeGovernor;

  private InMemoryColumn(
      LogicalType type,
      Kind kind,
      int rows,
      long[] values,
      long[] highs,
      byte[] bytes,
      int[] offsets,
      long[] validity,
      boolean hasNulls) {
    this.type = type.id();
    this.decimalType = type.id() == LogicalTypeId.DECIMAL ? type : null;
    this.kind = kind;
    this.rows = rows;
    this.values = values;
    this.highs = highs;
    this.bytes = bytes;
    this.offsets = offsets;
    this.validity = validity;
    this.hasNulls = hasNulls;
    this.nestedType = null;
    this.nestedLayout = null;
    this.store = null;
    this.storeGovernor = null;
  }

  private InMemoryColumn(
      LogicalType nestedType,
      VectorLayout layout,
      int rows,
      ValueVector store,
      MemoryGovernor storeGovernor) {
    this.type = nestedType.id();
    this.decimalType = null;
    this.kind = Kind.NESTED;
    this.rows = rows;
    this.values = null;
    this.highs = null;
    this.bytes = null;
    this.offsets = null;
    this.validity = null;
    this.hasNulls = false;
    this.nestedType = nestedType;
    this.nestedLayout = layout;
    this.store = store;
    this.storeGovernor = storeGovernor;
  }

  /** The governor of the nested store, for the scratch of nested scans. */
  MemoryGovernor storeGovernor() {
    return storeGovernor;
  }

  /** Whether {@code type} is a nested type that {@link #freezeNested} stores. */
  static boolean isNestedType(LogicalTypeId type) {
    return switch (type) {
      case LIST, ARRAY, STRUCT, MAP, UNION -> true;
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          SERIAL,
          BOOL,
          INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          DECIMAL,
          UINT128,
          STRING,
          BLOB,
          POINTER,
          UUID,
          JSON,
          INTERNAL_ID ->
          false;
    };
  }

  /**
   * Freezes {@code input}, values of the {@link NestedTestValues} representation, into a new store
   * of {@code type}'s execution layout governed by {@code governor} and registered in {@code
   * scope}. The input is written batch by batch into temporary vectors under a private scope that
   * closes before this returns, and appended to the store with the shared copy operations, so no
   * input object stays reachable from the column.
   *
   * @throws IllegalArgumentException for a value that does not fit {@code type}, or a type without
   *     an execution layout
   */
  static InMemoryColumn freezeNested(
      String where, LogicalType type, Object[] input, MemoryGovernor governor, MemoryScope scope) {
    VectorLayout layout;
    try {
      layout = NestedVectors.layoutOf(type);
    } catch (RuntimeException unsupported) {
      throw new IllegalArgumentException(
          where + ": type " + type + " has no nested execution layout: " + unsupported.getMessage(),
          unsupported);
    }
    int rows = input.length;
    ValueVector store = NestedValues.newStore(layout, rows, 0, governor, scope);
    try (NestedValues copies = new NestedValues(layout, governor);
        MemoryScope build = MemoryScope.create("in-memory-nested-freeze", ScopeRole.WORKER)) {
      List<Object> values = Arrays.asList(input);
      for (int from = 0; from < rows; from += Limits.DEFAULT_VECTOR_CAPACITY) {
        int count = Math.min(Limits.DEFAULT_VECTOR_CAPACITY, rows - from);
        try (DataChunk chunk = DataChunk.create(count, governor, build)) {
          ValueVector batch =
              NestedTestValues.vector(
                  type, values.subList(from, from + count), chunk.state(), governor, build);
          chunk.setVector(0, batch);
          copies.appendRange(batch.view(), 0, count, store, from);
        }
      }
    } catch (RuntimeException misfit) {
      store.closeAndReleaseStorage();
      throw new IllegalArgumentException(
          where + ": values do not fit type " + type + ": " + misfit, misfit);
    }
    return new InMemoryColumn(type, layout, rows, store, governor);
  }

  /**
   * The decoded body kind of {@code type}, or {@code null} when the native scan decodes none: a
   * decimal decodes as the integer of its physical width (change 123).
   */
  private static Kind kindOf(LogicalType type) {
    if (type.id() != LogicalTypeId.DECIMAL) {
      return kindOf(type.id());
    }
    return switch (type.physicalType().width()) {
      case 2 -> Kind.INT16;
      case 4 -> Kind.INT32;
      case 8 -> Kind.INT64;
      default -> Kind.INT128;
    };
  }

  private static Kind kindOf(LogicalTypeId type) {
    return switch (type) {
      case INT64 -> Kind.INT64;
      // A timestamp stores its raw count in its unit, as INT64 (change 124, design D3).
      case TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ -> Kind.INT64;
      case INT32 -> Kind.INT32;
      case INT16 -> Kind.INT16;
      case INT8 -> Kind.INT8;
      case UINT64 -> Kind.UINT64;
      case UINT32 -> Kind.UINT32;
      case UINT16 -> Kind.UINT16;
      case UINT8 -> Kind.UINT8;
      case INT128 -> Kind.INT128;
      case UINT128 -> Kind.UINT128;
      case INTERVAL -> Kind.INTERVAL;
      case DOUBLE -> Kind.DOUBLE;
      case FLOAT -> Kind.FLOAT;
      case DATE -> Kind.DATE;
      case BOOL -> Kind.BOOL;
      case STRING -> Kind.STRING;
      // A decimal needs its precision; see kindOf(LogicalType).
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          SERIAL,
          DECIMAL,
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
  static VectorLayout layoutOf(LogicalType type) {
    Kind kind = kindOf(type);
    if (kind == null) {
      return null;
    }
    return switch (kind) {
      case BOOL -> VectorLayout.booleanLayout(true);
      case STRING -> VectorLayout.utf8(true);
      case NESTED -> throw new IllegalStateException("nested layouts follow the complete type");
      case INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          UINT128,
          INTERVAL,
          DOUBLE,
          FLOAT,
          DATE ->
          VectorLayout.fixedWidth(kind.width, true);
    };
  }

  /**
   * Validates and freezes {@code input}; {@code where} names the table and property for messages.
   *
   * @throws IllegalArgumentException for a value that does not fit {@code type}
   */
  static InMemoryColumn freeze(String where, LogicalType type, Object[] input) {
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
          throw misfit(where, row, type.id(), value);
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
      return new InMemoryColumn(type, kind, rows, null, null, bytes, offsets, validity, hasNulls);
    }
    long[] values = new long[rows];
    long[] highs = kind.width == 16 ? new long[rows] : null;
    for (int row = 0; row < rows; row++) {
      if (input[row] == null) {
        continue;
      }
      if (kind == Kind.INTERVAL) {
        if (!(input[row] instanceof Int128 words)) {
          throw misfit(where, row, type.id(), input[row]);
        }
        values[row] = words.low();
        highs[row] = words.high();
      } else if (type.id() == LogicalTypeId.DECIMAL || kind.width == 16) {
        BigInteger exact = exact(where, row, type, input[row]);
        values[row] = exact.longValue();
        if (highs != null) {
          highs[row] = exact.shiftRight(64).longValue();
        }
      } else {
        values[row] = raw(where, row, kind, type.id(), input[row]);
      }
    }
    return new InMemoryColumn(type, kind, rows, values, highs, null, null, validity, hasNulls);
  }

  /**
   * The exact integer of a 128-bit value ({@code BigInteger}, or a {@code Long} for {@code INT128})
   * or the scaled integer of a decimal ({@code BigDecimal} whose scale is at most the type's), or
   * the misfit failure when it leaves the type's range.
   */
  private static BigInteger exact(String where, int row, LogicalType type, Object value) {
    BigInteger exact;
    BigInteger min;
    BigInteger max;
    if (type.id() == LogicalTypeId.DECIMAL) {
      LogicalType.DecimalTypeInfo decimal = (LogicalType.DecimalTypeInfo) type.extraTypeInfo();
      if (!(value instanceof java.math.BigDecimal number) || number.scale() > decimal.scale()) {
        throw misfit(where, row, type.id(), value);
      }
      exact = number.setScale(decimal.scale()).unscaledValue();
      max = BigInteger.TEN.pow(decimal.precision()).subtract(BigInteger.ONE);
      min = max.negate();
    } else {
      exact =
          switch (value) {
            case BigInteger big -> big;
            case Long l when type.id() == LogicalTypeId.INT128 -> BigInteger.valueOf(l);
            default -> throw misfit(where, row, type.id(), value);
          };
      boolean unsigned = type.id() == LogicalTypeId.UINT128;
      min = unsigned ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(127).negate();
      max = BigInteger.ONE.shiftLeft(unsigned ? 128 : 127).subtract(BigInteger.ONE);
    }
    if (exact.compareTo(min) < 0 || exact.compareTo(max) > 0) {
      throw misfit(where, row, type.id(), value);
    }
    return exact;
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
      case INT128, UINT128, INTERVAL ->
          throw new IllegalStateException("16-byte values are two words");
      case STRING -> throw new IllegalStateException("strings have no raw form");
      case NESTED -> throw new IllegalStateException("nested values have no raw form");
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

  /** The execution layout scans of this column produce. */
  VectorLayout layout() {
    return kind == Kind.NESTED
        ? nestedLayout
        : layoutOf(decimalType != null ? decimalType : LogicalType.of(type));
  }

  /** Whether the column is a nested store, scanned through {@link NestedValues}. */
  boolean isNested() {
    return kind == Kind.NESTED;
  }

  /** The complete parameterized type of a nested column. */
  LogicalType nestedType() {
    return nestedType;
  }

  /**
   * The read view of a nested column's store, valid until {@link #close()}; one per scan, never per
   * batch.
   *
   * @throws IllegalStateException if the column is not nested or its tables are closed
   */
  VectorView nestedStoreView() {
    if (kind != Kind.NESTED) {
      throw new IllegalStateException("column of type " + type + " is not nested");
    }
    if (store.isClosed()) {
      throw new IllegalStateException("the in-memory tables of this nested column are closed");
    }
    return store.storeView();
  }

  /** The bytes of the nested store tree; zero for other columns. */
  long nativeBytes() {
    return kind == Kind.NESTED && !store.isClosed() ? store.allocatedTreeBytes() : 0;
  }

  /** Releases a nested column's store now; a no-op for heap columns. Idempotent. */
  void close() {
    if (store != null) {
      store.closeAndReleaseStorage();
    }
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
    if (kind == Kind.NESTED) {
      return nestedStoreView().isValid(row);
    }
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
    if (kind == Kind.NESTED) {
      return NestedTestValues.read(nestedStoreView(), row);
    }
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
      case INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8 ->
          decimalType == null
              ? values[row]
              : new java.math.BigDecimal(
                  BigInteger.valueOf(values[row]),
                  ((LogicalType.DecimalTypeInfo) decimalType.extraTypeInfo()).scale());
      case INTERVAL -> new Int128(values[row], highs[row]);
      case INT128, UINT128 -> {
        BigInteger words =
            BigInteger.valueOf(highs[row])
                .shiftLeft(64)
                .add(new BigInteger(Long.toUnsignedString(values[row])));
        BigInteger exact =
            kind == Kind.UINT128 && words.signum() < 0
                ? words.add(BigInteger.ONE.shiftLeft(128))
                : words;
        yield decimalType == null
            ? exact
            : new java.math.BigDecimal(
                exact, ((LogicalType.DecimalTypeInfo) decimalType.extraTypeInfo()).scale());
      }
      case NESTED -> throw new IllegalStateException("nested values are read above");
    };
  }

  /**
   * Writes rows {@code rows[0, count)} into output rows {@code [0, count)}: every row valid first,
   * then nulls cleared, then the values, as the native column scan does.
   */
  void write(ValueVector output, int[] rows, int count) {
    if (kind == Kind.NESTED) {
      throw new IllegalStateException(
          "nested columns are copied with the scan's NestedValues, not written");
    }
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
      case NESTED -> throw new IllegalStateException("nested columns are rejected above");
      case STRING -> writeStrings(output, rows, count);
      case BOOL -> {
        for (int i = 0; i < count; i++) {
          out.setBoolean(i, values[rows[i]] != 0);
        }
      }
      case INT128, UINT128, INTERVAL -> {
        for (int i = 0; i < count; i++) {
          out.setInt128(i, values[rows[i]], highs[rows[i]]);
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
