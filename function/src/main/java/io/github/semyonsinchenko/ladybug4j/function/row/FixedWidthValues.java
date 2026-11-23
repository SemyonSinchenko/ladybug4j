package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.OrderKeyDefinitions;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The row-format owner of the fixed-width forms {@code FIXED_1} through {@code FIXED_16}: store,
 * widened load, range copy, gather copy, single-value copy, and the order-key encoding of the
 * signed 8- and 4-byte forms.
 *
 * <p>Every batch method has one counted loop per width, chosen by one switch before the loop. The
 * store order and offsets are those of the row layout: little-endian values at {@code row * width},
 * and for width 16 the low {@code long} then the high {@code long}. No method allocates.
 *
 * <p>Lifetime: stateless utility.
 */
public final class FixedWidthValues {

  private static final ValueLayout.OfLong BE_LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt BE_INT =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN);

  private static final ValueLayout.OfShort BE_SHORT =
      ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN);

  private FixedWidthValues() {}

  /** Appends {@code count} values of {@code view} at {@code positions} into {@code out}. */
  public static void append(
      ValueForm form,
      VectorView view,
      int[] positions,
      int count,
      MemorySegment out,
      long startRow) {
    switch (form) {
      case FIXED_16 -> {
        for (int i = 0; i < count; i++) {
          long at = (startRow + i) << 4;
          int position = positions[i];
          out.set(NativeLayouts.LE_LONG, at, view.int128Low(position));
          out.set(NativeLayouts.LE_LONG, at + 8, view.int128High(position));
        }
      }
      case FIXED_8 -> {
        for (int i = 0; i < count; i++) {
          out.set(NativeLayouts.LE_LONG, (startRow + i) << 3, view.getLong(positions[i]));
        }
      }
      case FIXED_4 -> {
        for (int i = 0; i < count; i++) {
          out.set(NativeLayouts.LE_INT, (startRow + i) << 2, view.getInt(positions[i]));
        }
      }
      case FIXED_2 -> {
        for (int i = 0; i < count; i++) {
          out.set(NativeLayouts.LE_SHORT, (startRow + i) << 1, view.getShort(positions[i]));
        }
      }
      case FIXED_1 -> {
        for (int i = 0; i < count; i++) {
          out.set(ValueLayout.JAVA_BYTE, startRow + i, view.getByte(positions[i]));
        }
      }
      case BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("not a fixed-width form: " + form);
    }
  }

  /** Appends {@code count} rows of {@code in} selected by {@code rows} into {@code out}. */
  public static void appendRows(
      ValueForm form, MemorySegment in, long[] rows, int count, MemorySegment out, long startRow) {
    int width = fixedWidth(form);
    for (int i = 0; i < count; i++) {
      MemorySegment.copy(in, rows[i] * width, out, (startRow + i) * width, width);
    }
  }

  /**
   * The widened value of a 1-, 2-, 4- or 8-byte fixed value: sign-extending, as the row-format
   * reader always has.
   */
  public static long longAt(ValueForm form, MemorySegment in, long row) {
    return switch (form) {
      case FIXED_8 -> in.get(NativeLayouts.LE_LONG, row << 3);
      case FIXED_4 -> in.get(NativeLayouts.LE_INT, row << 2);
      case FIXED_2 -> in.get(NativeLayouts.LE_SHORT, row << 1);
      case FIXED_1 -> in.get(ValueLayout.JAVA_BYTE, row);
      case FIXED_16 -> throw new IllegalStateException("a 16-byte value has no widened long load");
      case BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalStateException("not a fixed-width form: " + form);
    };
  }

  /** The one-byte value of {@code row}. */
  public static byte byteAt(MemorySegment in, long row) {
    return in.get(ValueLayout.JAVA_BYTE, row);
  }

  /** The two-byte, sign-extended value of {@code row}. */
  public static long shortAt(MemorySegment in, long row) {
    return in.get(NativeLayouts.LE_SHORT, row << 1);
  }

  /** The four-byte, sign-extended value of {@code row}. */
  public static long intAt(MemorySegment in, long row) {
    return in.get(NativeLayouts.LE_INT, row << 2);
  }

  /** The eight-byte value of {@code row}. */
  public static long longValueAt(MemorySegment in, long row) {
    return in.get(NativeLayouts.LE_LONG, row << 3);
  }

  /** The low 64 bits of a 16-byte {@code INT128} value. */
  public static long int128LowAt(MemorySegment in, long row) {
    return in.get(NativeLayouts.LE_LONG, row << 4);
  }

  /** The high 64 bits, sign included, of a 16-byte {@code INT128} value. */
  public static long int128HighAt(MemorySegment in, long row) {
    return in.get(NativeLayouts.LE_LONG, (row << 4) + 8);
  }

  /**
   * Copies rows {@code [start, start + count)} of {@code in} into {@code out} rows {@code [0,
   * count)}.
   */
  public static void copyRange(
      ValueForm form,
      MemorySegment in,
      MemorySegment validity,
      long start,
      int count,
      ValueVector out) {
    VectorView view = out.openWriteView(0, count);
    switch (form) {
      case FIXED_16 -> {
        for (int i = 0; i < count; i++) {
          long row = start + i;
          view.setInt128(i, int128LowAt(in, row), int128HighAt(in, row));
        }
      }
      case FIXED_8 -> {
        for (int i = 0; i < count; i++) {
          view.setLong(i, in.get(NativeLayouts.LE_LONG, (start + i) << 3));
        }
      }
      case FIXED_4 -> {
        for (int i = 0; i < count; i++) {
          view.setInt(i, in.get(NativeLayouts.LE_INT, (start + i) << 2));
        }
      }
      case FIXED_2 -> {
        for (int i = 0; i < count; i++) {
          view.setShort(i, in.get(NativeLayouts.LE_SHORT, (start + i) << 1));
        }
      }
      case FIXED_1 -> {
        for (int i = 0; i < count; i++) {
          view.setByte(i, in.get(ValueLayout.JAVA_BYTE, start + i));
        }
      }
      case BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("not a fixed-width form: " + form);
    }
    RowValidity.copyRange(validity, start, count, view);
  }

  /**
   * Copies {@code rows[from..from + count)} of {@code in} into {@code out} rows {@code [0, count)}.
   */
  public static void gather(
      ValueForm form,
      MemorySegment in,
      MemorySegment validity,
      long[] rows,
      int from,
      int count,
      ValueVector out,
      int outRow) {
    VectorView view = out.openWriteView(outRow, outRow + count);
    switch (form) {
      case FIXED_16 -> {
        for (int i = 0; i < count; i++) {
          long row = rows[from + i];
          view.setInt128(i, int128LowAt(in, row), int128HighAt(in, row));
        }
      }
      case FIXED_8 -> {
        for (int i = 0; i < count; i++) {
          view.setLong(i, in.get(NativeLayouts.LE_LONG, rows[from + i] << 3));
        }
      }
      case FIXED_4 -> {
        for (int i = 0; i < count; i++) {
          view.setInt(i, in.get(NativeLayouts.LE_INT, rows[from + i] << 2));
        }
      }
      case FIXED_2 -> {
        for (int i = 0; i < count; i++) {
          view.setShort(i, in.get(NativeLayouts.LE_SHORT, rows[from + i] << 1));
        }
      }
      case FIXED_1 -> {
        for (int i = 0; i < count; i++) {
          view.setByte(i, in.get(ValueLayout.JAVA_BYTE, rows[from + i]));
        }
      }
      case BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("not a fixed-width form: " + form);
    }
    RowValidity.copyGather(validity, rows, from, count, view);
  }

  /** Copies the one-byte value of {@code row} to {@code out} at {@code position}. */
  public static void copyByteValue(MemorySegment in, long row, VectorView out, int position) {
    out.setByte(position, in.get(ValueLayout.JAVA_BYTE, row));
  }

  /** Copies the two-byte value of {@code row} to {@code out} at {@code position}. */
  public static void copyShortValue(MemorySegment in, long row, VectorView out, int position) {
    out.setShort(position, in.get(NativeLayouts.LE_SHORT, row << 1));
  }

  /** Copies the four-byte value of {@code row} to {@code out} at {@code position}. */
  public static void copyIntValue(MemorySegment in, long row, VectorView out, int position) {
    out.setInt(position, in.get(NativeLayouts.LE_INT, row << 2));
  }

  /** Copies the eight-byte value of {@code row} to {@code out} at {@code position}. */
  public static void copyLongValue(MemorySegment in, long row, VectorView out, int position) {
    out.setLong(position, in.get(NativeLayouts.LE_LONG, row << 3));
  }

  /** Copies the 16-byte value of {@code row} to {@code out} at {@code position}. */
  public static void copyInt128Value(MemorySegment in, long row, VectorView out, int position) {
    long at = row << 4;
    out.setInt128(
        position, in.get(NativeLayouts.LE_LONG, at), in.get(NativeLayouts.LE_LONG, at + 8));
  }

  /** Copies a one-byte value from another vector. */
  public static void copyVectorByte(VectorView source, int row, VectorView out, int position) {
    out.setByte(position, source.getByte(row));
  }

  /** Copies a two-byte value from another vector. */
  public static void copyVectorShort(VectorView source, int row, VectorView out, int position) {
    out.setShort(position, source.getShort(row));
  }

  /** Copies a four-byte value from another vector. */
  public static void copyVectorInt(VectorView source, int row, VectorView out, int position) {
    out.setInt(position, source.getInt(row));
  }

  /** Copies an eight-byte value from another vector. */
  public static void copyVectorLong(VectorView source, int row, VectorView out, int position) {
    out.setLong(position, source.getLong(row));
  }

  /** Copies a 16-byte value from another vector. */
  public static void copyVectorInt128(VectorView source, int row, VectorView out, int position) {
    out.setInt128(position, source.int128Low(row), source.int128High(row));
  }

  /**
   * Encodes the 16-, 8-, 4-, 2- and 1-byte integer order keys of {@code positions} into {@code
   * records}, each at {@code at + i * stride}: the null byte, then the big-endian value,
   * sign-flipped for a signed type and unchanged for an {@code unsigned} one, all inverted when
   * {@code desc}. {@code DATE} is a signed 4-byte key and each timestamp type a signed 8-byte key
   * over its stored value, byte-identical to an {@code INT64} key. The width and signedness are
   * dispatched once per call; each case is one primitive loop.
   */
  public static void encodeOrderKeys(
      ValueForm form,
      boolean unsigned,
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    // Change 132.2: one small method per width. The whole switch in one method failed C1's
    // profiling tier ("out of virtual registers in linear scan") in every fork that sorted, so it
    // reached C2 only at random and those JVMs settled into a slow steady state.
    switch (form) {
      case FIXED_8 -> encodeLongKeys(unsigned, view, positions, count, records, at, stride, desc);
      case FIXED_4 -> encodeIntKeys(unsigned, view, positions, count, records, at, stride, desc);
      case FIXED_2 -> encodeShortKeys(unsigned, view, positions, count, records, at, stride, desc);
      case FIXED_1 -> encodeByteKeys(unsigned, view, positions, count, records, at, stride, desc);
      case FIXED_16 ->
          encodeInt128Keys(unsigned, view, positions, count, records, at, stride, desc);
      case BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no order key for " + form);
    }
  }

  private static void encodeLongKeys(
      boolean unsigned,
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    byte flag = desc ? (byte) 0xFF : 0;
    long mask = desc ? -1L : 0L;
    if (unsigned) {
      for (int i = 0; i < count; i++, at += stride) {
        int position = positions[i];
        if (view.mayHaveNulls() && !view.isValid(position)) {
          records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
          records.set(BE_LONG, at + 1, ~mask);
        } else {
          records.set(ValueLayout.JAVA_BYTE, at, flag);
          records.set(
              BE_LONG, at + 1, OrderKeyDefinitions.normalizeUInt64(view.getLong(position), mask));
        }
      }
    } else {
      for (int i = 0; i < count; i++, at += stride) {
        int position = positions[i];
        if (view.mayHaveNulls() && !view.isValid(position)) {
          records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
          records.set(BE_LONG, at + 1, ~mask);
        } else {
          records.set(ValueLayout.JAVA_BYTE, at, flag);
          records.set(
              BE_LONG, at + 1, OrderKeyDefinitions.normalizeInt64(view.getLong(position), mask));
        }
      }
    }
  }

  private static void encodeIntKeys(
      boolean unsigned,
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    byte flag = desc ? (byte) 0xFF : 0;
    int mask = desc ? -1 : 0;
    if (unsigned) {
      for (int i = 0; i < count; i++, at += stride) {
        int position = positions[i];
        if (view.mayHaveNulls() && !view.isValid(position)) {
          records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
          records.set(BE_INT, at + 1, ~mask);
        } else {
          records.set(ValueLayout.JAVA_BYTE, at, flag);
          records.set(
              BE_INT, at + 1, OrderKeyDefinitions.normalizeUInt32(view.getInt(position), mask));
        }
      }
    } else {
      for (int i = 0; i < count; i++, at += stride) {
        int position = positions[i];
        if (view.mayHaveNulls() && !view.isValid(position)) {
          records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
          records.set(BE_INT, at + 1, ~mask);
        } else {
          records.set(ValueLayout.JAVA_BYTE, at, flag);
          records.set(
              BE_INT, at + 1, OrderKeyDefinitions.normalizeInt32(view.getInt(position), mask));
        }
      }
    }
  }

  private static void encodeShortKeys(
      boolean unsigned,
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    byte flag = desc ? (byte) 0xFF : 0;
    int mask = desc ? 0xFFFF : 0;
    if (unsigned) {
      for (int i = 0; i < count; i++, at += stride) {
        int position = positions[i];
        if (view.mayHaveNulls() && !view.isValid(position)) {
          records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
          records.set(BE_SHORT, at + 1, (short) ~mask);
        } else {
          records.set(ValueLayout.JAVA_BYTE, at, flag);
          records.set(
              BE_SHORT, at + 1, OrderKeyDefinitions.normalizeUInt16(view.getShort(position), mask));
        }
      }
    } else {
      for (int i = 0; i < count; i++, at += stride) {
        int position = positions[i];
        if (view.mayHaveNulls() && !view.isValid(position)) {
          records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
          records.set(BE_SHORT, at + 1, (short) ~mask);
        } else {
          records.set(ValueLayout.JAVA_BYTE, at, flag);
          records.set(
              BE_SHORT, at + 1, OrderKeyDefinitions.normalizeInt16(view.getShort(position), mask));
        }
      }
    }
  }

  private static void encodeByteKeys(
      boolean unsigned,
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    byte flag = desc ? (byte) 0xFF : 0;
    int mask = desc ? 0xFF : 0;
    if (unsigned) {
      for (int i = 0; i < count; i++, at += stride) {
        int position = positions[i];
        if (view.mayHaveNulls() && !view.isValid(position)) {
          records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
          records.set(ValueLayout.JAVA_BYTE, at + 1, (byte) ~mask);
        } else {
          records.set(ValueLayout.JAVA_BYTE, at, flag);
          records.set(
              ValueLayout.JAVA_BYTE,
              at + 1,
              OrderKeyDefinitions.normalizeUInt8(view.getByte(position), mask));
        }
      }
    } else {
      for (int i = 0; i < count; i++, at += stride) {
        int position = positions[i];
        if (view.mayHaveNulls() && !view.isValid(position)) {
          records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
          records.set(ValueLayout.JAVA_BYTE, at + 1, (byte) ~mask);
        } else {
          records.set(ValueLayout.JAVA_BYTE, at, flag);
          records.set(
              ValueLayout.JAVA_BYTE,
              at + 1,
              OrderKeyDefinitions.normalizeInt8(view.getByte(position), mask));
        }
      }
    }
  }

  /** Change 123: the high word, then the low word, both big-endian; INT128 flips the sign. */
  private static void encodeInt128Keys(
      boolean unsigned,
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    byte flag = desc ? (byte) 0xFF : 0;
    long mask = desc ? -1L : 0L;
    for (int i = 0; i < count; i++, at += stride) {
      int position = positions[i];
      if (view.mayHaveNulls() && !view.isValid(position)) {
        records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
        records.set(BE_LONG, at + 1, ~mask);
        records.set(BE_LONG, at + 9, ~mask);
      } else {
        long low = view.int128Low(position);
        long high = view.int128High(position);
        records.set(ValueLayout.JAVA_BYTE, at, flag);
        records.set(
            BE_LONG,
            at + 1,
            unsigned
                ? OrderKeyDefinitions.normalizeUInt128High(high, mask)
                : OrderKeyDefinitions.normalizeInt128High(high, mask));
        records.set(
            BE_LONG,
            at + 9,
            unsigned
                ? OrderKeyDefinitions.normalizeUInt128Low(low, mask)
                : OrderKeyDefinitions.normalizeInt128Low(low, mask));
      }
    }
  }

  /**
   * Encodes {@code INTERVAL} order keys: the null byte, then {@code keyDays} with its sign flipped
   * and {@code keyMicro}, both big-endian, all inverted when {@code desc}. Equal values of
   * different spelling encode to the same bytes.
   */
  public static void encodeIntervalOrderKeys(
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    byte flag = desc ? (byte) 0xFF : 0;
    long mask = desc ? -1L : 0L;
    for (int i = 0; i < count; i++, at += stride) {
      int position = positions[i];
      if (view.mayHaveNulls() && !view.isValid(position)) {
        records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
        records.set(BE_LONG, at + 1, ~mask);
        records.set(BE_LONG, at + 9, ~mask);
      } else {
        long word0 = view.int128Low(position);
        long micros = view.int128High(position);
        records.set(ValueLayout.JAVA_BYTE, at, flag);
        records.set(BE_LONG, at + 1, IntervalDefinitions.orderKeyDays(word0, micros, mask));
        records.set(BE_LONG, at + 9, IntervalDefinitions.orderKeyMicro(micros, mask));
      }
    }
  }

  /**
   * Encodes the {@code DOUBLE} ({@code FIXED_8}) or {@code FLOAT} ({@code FIXED_4}) order keys of
   * {@code positions} into {@code records}, each at {@code at + i * stride}: the null byte, then
   * the big-endian bits normalized by {@code OrderKeyDefinitions} into the total order of {@link
   * Double#compare} and {@link Float#compare} (every NaN canonical, then all inverted when the sign
   * bit is set, else the sign bit flipped), all inverted when {@code desc}.
   */
  public static void encodeFloatingOrderKeys(
      ValueForm form,
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    byte flag = desc ? (byte) 0xFF : 0;
    switch (form) {
      case FIXED_8 -> {
        long mask = desc ? -1L : 0L;
        for (int i = 0; i < count; i++, at += stride) {
          int position = positions[i];
          if (view.mayHaveNulls() && !view.isValid(position)) {
            records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
            records.set(BE_LONG, at + 1, ~mask);
          } else {
            records.set(ValueLayout.JAVA_BYTE, at, flag);
            records.set(
                BE_LONG,
                at + 1,
                OrderKeyDefinitions.normalizeDouble(view.getDouble(position), mask));
          }
        }
      }
      case FIXED_4 -> {
        int mask = desc ? -1 : 0;
        for (int i = 0; i < count; i++, at += stride) {
          int position = positions[i];
          if (view.mayHaveNulls() && !view.isValid(position)) {
            records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
            records.set(BE_INT, at + 1, ~mask);
          } else {
            records.set(ValueLayout.JAVA_BYTE, at, flag);
            records.set(
                BE_INT, at + 1, OrderKeyDefinitions.normalizeFloat(view.getFloat(position), mask));
          }
        }
      }
      case FIXED_2,
          FIXED_1,
          FIXED_16,
          BOOLEAN,
          UTF8,
          INTERNAL_ID,
          LIST,
          FIXED_LIST,
          STRUCT,
          DENSE_UNION ->
          throw new IllegalArgumentException("no floating order key for " + form);
    }
  }

  /**
   * The top-k boundary pre-filter over the first order key: compacts {@code positions[0, count)} in
   * place to the rows whose key, encoded as {@link #encodeOrderKeys} or {@link
   * #encodeFloatingOrderKeys} would encode it, orders at or before the encoded key at {@code
   * boundaryAt} of {@code records}, and returns how many it kept. A row it drops orders strictly
   * after the boundary on this key, so the full record comparison would reject it too; a tie is
   * kept for that comparison. The key is never written: each row's key is normalized by the same
   * {@code OrderKeyDefinitions} function as the encoder and compared with the boundary's bytes as
   * one unsigned word, behind the null byte. The view is read raw once its segments are taken.
   *
   * @throws IllegalArgumentException for a form other than the 8-, 4-, 2- and 1-byte forms
   */
  public static int keepOrderKeysAtMost(
      ValueForm form,
      boolean unsigned,
      boolean floating,
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long boundaryAt,
      boolean desc) {
    int boundaryNull = Byte.toUnsignedInt(records.get(ValueLayout.JAVA_BYTE, boundaryAt));
    // One small method per width, as for the encoders (change 132.2).
    return switch (form) {
      case FIXED_8 ->
          keepLongKeysAtMost(
              unsigned,
              floating,
              view,
              positions,
              count,
              boundaryNull,
              records.get(BE_LONG, boundaryAt + 1),
              desc);
      case FIXED_4 ->
          keepIntKeysAtMost(
              unsigned,
              floating,
              view,
              positions,
              count,
              boundaryNull,
              Integer.toUnsignedLong(records.get(BE_INT, boundaryAt + 1)),
              desc);
      case FIXED_2 ->
          keepShortKeysAtMost(
              unsigned,
              view,
              positions,
              count,
              boundaryNull,
              Short.toUnsignedInt(records.get(BE_SHORT, boundaryAt + 1)),
              desc);
      case FIXED_1 ->
          keepByteKeysAtMost(
              unsigned,
              view,
              positions,
              count,
              boundaryNull,
              Byte.toUnsignedInt(records.get(ValueLayout.JAVA_BYTE, boundaryAt + 1)),
              desc);
      case FIXED_16, BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no boundary pre-filter for " + form);
    };
  }

  private static int keepLongKeysAtMost(
      boolean unsigned,
      boolean floating,
      VectorView view,
      int[] positions,
      int count,
      int boundaryNull,
      long boundaryWord,
      boolean desc) {
    MemorySegment data = view.data();
    long base = view.base();
    boolean nulls = view.mayHaveNulls();
    MemorySegment validity = nulls ? view.validity() : MemorySegment.NULL;
    int flag = desc ? 0xFF : 0;
    long mask = desc ? -1L : 0L;
    int kept = 0;
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      long row = base + position;
      int nullByte;
      long word;
      if (nulls && !Validity.isValid(validity, row)) {
        nullByte = flag ^ 0xFF;
        word = ~mask;
      } else {
        nullByte = flag;
        word =
            floating
                ? OrderKeyDefinitions.normalizeDouble(
                    data.get(NativeLayouts.LE_DOUBLE, row << 3), mask)
                : unsigned
                    ? OrderKeyDefinitions.normalizeUInt64(
                        data.get(NativeLayouts.LE_LONG, row << 3), mask)
                    : OrderKeyDefinitions.normalizeInt64(
                        data.get(NativeLayouts.LE_LONG, row << 3), mask);
      }
      if (nullByte < boundaryNull
          || (nullByte == boundaryNull && Long.compareUnsigned(word, boundaryWord) <= 0)) {
        positions[kept++] = position;
      }
    }
    return kept;
  }

  private static int keepIntKeysAtMost(
      boolean unsigned,
      boolean floating,
      VectorView view,
      int[] positions,
      int count,
      int boundaryNull,
      long boundaryWord,
      boolean desc) {
    MemorySegment data = view.data();
    long base = view.base();
    boolean nulls = view.mayHaveNulls();
    MemorySegment validity = nulls ? view.validity() : MemorySegment.NULL;
    int flag = desc ? 0xFF : 0;
    int mask = desc ? -1 : 0;
    int kept = 0;
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      long row = base + position;
      int nullByte;
      int word;
      if (nulls && !Validity.isValid(validity, row)) {
        nullByte = flag ^ 0xFF;
        word = ~mask;
      } else {
        nullByte = flag;
        word =
            floating
                ? OrderKeyDefinitions.normalizeFloat(
                    data.get(NativeLayouts.LE_FLOAT, row << 2), mask)
                : unsigned
                    ? OrderKeyDefinitions.normalizeUInt32(
                        data.get(NativeLayouts.LE_INT, row << 2), mask)
                    : OrderKeyDefinitions.normalizeInt32(
                        data.get(NativeLayouts.LE_INT, row << 2), mask);
      }
      if (nullByte < boundaryNull
          || (nullByte == boundaryNull && Integer.toUnsignedLong(word) <= boundaryWord)) {
        positions[kept++] = position;
      }
    }
    return kept;
  }

  private static int keepShortKeysAtMost(
      boolean unsigned,
      VectorView view,
      int[] positions,
      int count,
      int boundaryNull,
      int boundaryWord,
      boolean desc) {
    MemorySegment data = view.data();
    long base = view.base();
    boolean nulls = view.mayHaveNulls();
    MemorySegment validity = nulls ? view.validity() : MemorySegment.NULL;
    int flag = desc ? 0xFF : 0;
    int mask = desc ? 0xFFFF : 0;
    int kept = 0;
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      long row = base + position;
      int nullByte;
      short word;
      if (nulls && !Validity.isValid(validity, row)) {
        nullByte = flag ^ 0xFF;
        word = (short) ~mask;
      } else {
        nullByte = flag;
        short value = data.get(NativeLayouts.LE_SHORT, row << 1);
        word =
            unsigned
                ? OrderKeyDefinitions.normalizeUInt16(value, mask)
                : OrderKeyDefinitions.normalizeInt16(value, mask);
      }
      if (nullByte < boundaryNull
          || (nullByte == boundaryNull && Short.toUnsignedInt(word) <= boundaryWord)) {
        positions[kept++] = position;
      }
    }
    return kept;
  }

  private static int keepByteKeysAtMost(
      boolean unsigned,
      VectorView view,
      int[] positions,
      int count,
      int boundaryNull,
      int boundaryWord,
      boolean desc) {
    MemorySegment data = view.data();
    long base = view.base();
    boolean nulls = view.mayHaveNulls();
    MemorySegment validity = nulls ? view.validity() : MemorySegment.NULL;
    int flag = desc ? 0xFF : 0;
    int mask = desc ? 0xFF : 0;
    int kept = 0;
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      long row = base + position;
      int nullByte;
      byte word;
      if (nulls && !Validity.isValid(validity, row)) {
        nullByte = flag ^ 0xFF;
        word = (byte) ~mask;
      } else {
        nullByte = flag;
        byte value = data.get(ValueLayout.JAVA_BYTE, row);
        word =
            unsigned
                ? OrderKeyDefinitions.normalizeUInt8(value, mask)
                : OrderKeyDefinitions.normalizeInt8(value, mask);
      }
      if (nullByte < boundaryNull
          || (nullByte == boundaryNull && Byte.toUnsignedInt(word) <= boundaryWord)) {
        positions[kept++] = position;
      }
    }
    return kept;
  }

  /** The storage width of a fixed form. */
  public static int fixedWidth(ValueForm form) {
    return switch (form) {
      case FIXED_1 -> 1;
      case FIXED_2 -> 2;
      case FIXED_4 -> 4;
      case FIXED_8 -> 8;
      case FIXED_16 -> 16;
      case BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("not a fixed-width form: " + form);
    };
  }
}
