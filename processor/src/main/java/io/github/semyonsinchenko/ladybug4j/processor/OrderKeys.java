package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.List;

/**
 * The byte-comparable key records of an order-by (change 45 design D3), after native {@code
 * OrderByKeyEncoder} ({@code src/processor/operator/order_by/order_by_key_encoder.cpp}). A record
 * holds every key in key order, then the 8-byte little-endian row number of its row in the run.
 * Each key is a null byte ({@code 0x00} for a value; a null fills the key's whole width with {@code
 * 0xFF}) followed by:
 *
 * <ul>
 *   <li>{@code BOOL}: one byte, 0 or 1;
 *   <li>{@code INT64}: 8 bytes, big-endian with the sign bit flipped;
 *   <li>{@code DATE}: 4 bytes, the int32 days big-endian with the sign bit flipped;
 *   <li>{@code STRING}: 12 prefix bytes, zero-padded, then one length byte {@code min(length, 13)}.
 * </ul>
 *
 * A descending key inverts every byte of the key, its null byte included, so nulls sort last
 * ascending and first descending, as native does. Unsigned comparison of the key bytes then gives
 * the order, except for two strings longer than 12 bytes with equal prefixes: such a key's full
 * strings decide ({@link #compare}). The length byte deliberately differs from native's {@code
 * 0x00}/{@code 0xFF} flag: it also orders short strings that differ only in trailing {@code \0}
 * bytes, which native leaves tied.
 *
 * <p>Encoding is one kernel per key and batch: one type dispatch, then a primitive loop over the
 * batch's positions with word-sized big-endian stores and no allocation.
 *
 * <p>Lifetime: immutable plan configuration ({@code IMMUTABLE_PLAN}).
 */
final class OrderKeys {

  /** The row-number suffix of every record. */
  static final int ROW_NUMBER_BYTES = 8;

  static final int STRING_PREFIX_BYTES = 12;

  /** The length byte of a string longer than its prefix. */
  static final int LONG_STRING = STRING_PREFIX_BYTES + 1;

  private static final ValueLayout.OfLong BE_LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt BE_INT =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfShort BE_SHORT =
      ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  /** The order-key types that binding lets reach the processor. */
  enum KeyKind {
    BOOL(2),
    INT64(9),
    DATE(5),
    STRING(1 + STRING_PREFIX_BYTES + 1);

    final int width;

    KeyKind(int width) {
      this.width = width;
    }

    /** The kind of {@code type}, or {@code null} when it is not an order-key type. */
    static KeyKind of(LogicalTypeId type) {
      if (type == LogicalTypeId.BOOL) {
        return BOOL;
      }
      if (type == LogicalTypeId.INT64) {
        return INT64;
      }
      if (type == LogicalTypeId.DATE) {
        return DATE;
      }
      if (type == LogicalTypeId.STRING) {
        return STRING;
      }
      return null;
    }
  }

  private final KeyKind[] kinds;
  private final boolean[] descending;
  private final int[] offsets;
  private final int[] payloadColumns;
  private final int[] stringKeys;
  private final int keyBytes;
  private final int recordBytes;

  /**
   * @param payloadColumns each key's column in the run's payload buffer, where long strings are
   *     read for a full comparison
   */
  OrderKeys(List<KeyKind> kinds, List<Boolean> descending, int[] payloadColumns) {
    if (kinds.isEmpty() || kinds.size() != descending.size()) {
      throw new IllegalArgumentException("one direction per order key");
    }
    if (payloadColumns.length != kinds.size()) {
      throw new IllegalArgumentException("one payload column per order key");
    }
    this.kinds = kinds.toArray(KeyKind[]::new);
    this.descending = new boolean[kinds.size()];
    this.offsets = new int[kinds.size()];
    this.payloadColumns = payloadColumns.clone();
    int bytes = 0;
    int strings = 0;
    for (int k = 0; k < this.kinds.length; k++) {
      this.descending[k] = descending.get(k);
      offsets[k] = bytes;
      bytes += this.kinds[k].width;
      strings += this.kinds[k] == KeyKind.STRING ? 1 : 0;
    }
    this.stringKeys = new int[strings];
    int s = 0;
    for (int k = 0; k < this.kinds.length; k++) {
      if (this.kinds[k] == KeyKind.STRING) {
        stringKeys[s++] = k;
      }
    }
    this.keyBytes = bytes;
    this.recordBytes = bytes + ROW_NUMBER_BYTES;
  }

  /** The byte offset of {@code key} inside a record. */
  int offset(int key) {
    return offsets[key];
  }

  /** The bytes of every key; a record's row number follows them. */
  int keyBytes() {
    return keyBytes;
  }

  int recordBytes() {
    return recordBytes;
  }

  int stringKeyCount() {
    return stringKeys.length;
  }

  int stringKey(int index) {
    return stringKeys[index];
  }

  /** The row number stored in record {@code record}. */
  long rowNumber(MemorySegment records, long record) {
    return records.get(NativeLayouts.LE_LONG, record * recordBytes + keyBytes);
  }

  void setRowNumber(MemorySegment records, long record, long row) {
    records.set(NativeLayouts.LE_LONG, record * recordBytes + keyBytes, row);
  }

  /** Whether string key {@code key} of record {@code record} is longer than its prefix. */
  boolean isLongString(MemorySegment records, long record, int key) {
    int length =
        Byte.toUnsignedInt(
            records.get(
                ValueLayout.JAVA_BYTE,
                record * recordBytes + offsets[key] + STRING_PREFIX_BYTES + 1));
    return (descending[key] ? 0xFF - length : length) == LONG_STRING;
  }

  /**
   * Encodes key {@code key} of the values at {@code positions[0..count)} of {@code view} into
   * records {@code [firstRecord, firstRecord + count)}.
   */
  void encode(
      int key, VectorView view, int[] positions, int count, MemorySegment records, long first) {
    long stride = recordBytes;
    long at = first * stride + offsets[key];
    boolean nullable = view.mayHaveNulls();
    boolean desc = descending[key];
    switch (kinds[key]) {
      case BOOL -> {
        short value = desc ? (short) 0xFFFE : 0x0001;
        short isFalse = desc ? (short) 0xFFFF : 0x0000;
        short isNull = desc ? 0 : (short) 0xFFFF;
        for (int i = 0; i < count; i++, at += stride) {
          int position = positions[i];
          short encoded =
              nullable && !view.isValid(position)
                  ? isNull
                  : view.getBoolean(position) ? value : isFalse;
          records.set(BE_SHORT, at, encoded);
        }
      }
      case INT64 -> {
        byte flag = desc ? (byte) 0xFF : 0;
        long mask = desc ? -1L : 0L;
        for (int i = 0; i < count; i++, at += stride) {
          int position = positions[i];
          if (nullable && !view.isValid(position)) {
            records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
            records.set(BE_LONG, at + 1, ~mask);
          } else {
            records.set(ValueLayout.JAVA_BYTE, at, flag);
            records.set(BE_LONG, at + 1, (view.getLong(position) ^ Long.MIN_VALUE) ^ mask);
          }
        }
      }
      case DATE -> {
        byte flag = desc ? (byte) 0xFF : 0;
        int mask = desc ? -1 : 0;
        for (int i = 0; i < count; i++, at += stride) {
          int position = positions[i];
          if (nullable && !view.isValid(position)) {
            records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
            records.set(BE_INT, at + 1, ~mask);
          } else {
            records.set(ValueLayout.JAVA_BYTE, at, flag);
            records.set(BE_INT, at + 1, (view.getInt(position) ^ Integer.MIN_VALUE) ^ mask);
          }
        }
      }
      case STRING -> encodeStrings(view, positions, count, records, at, nullable, desc);
    }
  }

  private void encodeStrings(
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      boolean nullable,
      boolean desc) {
    long stride = recordBytes;
    MemorySegment data = view.data();
    byte flag = desc ? (byte) 0xFF : 0;
    long mask = desc ? -1L : 0L;
    for (int i = 0; i < count; i++, at += stride) {
      int position = positions[i];
      if (nullable && !view.isValid(position)) {
        records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
        records.set(BE_LONG, at + 1, ~mask);
        records.set(BE_INT, at + 9, (int) ~mask);
        records.set(ValueLayout.JAVA_BYTE, at + 13, (byte) ~flag);
        continue;
      }
      long start = view.utf8Start(position);
      long length = view.utf8End(position) - start;
      long high;
      int low;
      if (length >= STRING_PREFIX_BYTES) {
        high = data.get(BE_LONG, start);
        low = data.get(BE_INT, start + 8);
      } else {
        high = 0;
        low = 0;
        for (int b = 0; b < length; b++) {
          long value = Byte.toUnsignedLong(data.get(ValueLayout.JAVA_BYTE, start + b));
          if (b < 8) {
            high |= value << (56 - 8 * b);
          } else {
            low |= (int) (value << (24 - 8 * (b - 8)));
          }
        }
      }
      records.set(ValueLayout.JAVA_BYTE, at, flag);
      records.set(BE_LONG, at + 1, high ^ mask);
      records.set(BE_INT, at + 9, low ^ (int) mask);
      records.set(ValueLayout.JAVA_BYTE, at + 13, (byte) (Math.min(length, LONG_STRING) ^ flag));
    }
  }

  /**
   * Orders record {@code a} of {@code aRecords} against record {@code b} of {@code bRecords}: the
   * key bytes unsigned, except that a string key whose encodings are equal and long compares the
   * full strings from {@code aStore} and {@code bStore}, the run payload buffers the records' row
   * numbers address.
   */
  int compare(
      MemorySegment aRecords,
      long a,
      RowBuffer aStore,
      MemorySegment bRecords,
      long b,
      RowBuffer bStore) {
    long aAt = a * recordBytes;
    long bAt = b * recordBytes;
    long mismatch =
        MemorySegment.mismatch(aRecords, aAt, aAt + keyBytes, bRecords, bAt, bAt + keyBytes);
    for (int key : stringKeys) {
      if (mismatch >= 0 && offsets[key] + KeyKind.STRING.width > mismatch) {
        break;
      }
      if (!isLongString(aRecords, a, key)) {
        continue;
      }
      int column = payloadColumns[key];
      long aRow = rowNumber(aRecords, a);
      long bRow = rowNumber(bRecords, b);
      MemorySegment aEnds = aStore.offsets(column);
      MemorySegment bEnds = bStore.offsets(column);
      long aStart = aEnds.get(NativeLayouts.LE_LONG, aRow << 3);
      long bStart = bEnds.get(NativeLayouts.LE_LONG, bRow << 3);
      int order =
          compareBytes(
              aStore.bytes(column),
              aStart,
              aEnds.get(NativeLayouts.LE_LONG, (aRow + 1) << 3) - aStart,
              bStore.bytes(column),
              bStart,
              bEnds.get(NativeLayouts.LE_LONG, (bRow + 1) << 3) - bStart);
      if (order != 0) {
        return descending[key] ? -order : order;
      }
    }
    if (mismatch < 0) {
      return 0;
    }
    return Integer.compare(
        Byte.toUnsignedInt(aRecords.get(ValueLayout.JAVA_BYTE, aAt + mismatch)),
        Byte.toUnsignedInt(bRecords.get(ValueLayout.JAVA_BYTE, bAt + mismatch)));
  }

  /**
   * Orders the encoded record {@code a}, not yet stored, against record {@code b} of the same
   * records, stored in {@code store}: the top-k boundary filter. Key {@code key}'s string of record
   * {@code a} is still the value at {@code positions[keyChunks[key]][index]} of {@code views[key]}.
   */
  int compareUnstored(
      MemorySegment records,
      long a,
      VectorView[] views,
      int[][] positions,
      int[] keyChunks,
      int index,
      long b,
      RowBuffer store) {
    long aAt = a * recordBytes;
    long bAt = b * recordBytes;
    long mismatch =
        MemorySegment.mismatch(records, aAt, aAt + keyBytes, records, bAt, bAt + keyBytes);
    for (int key : stringKeys) {
      if (mismatch >= 0 && offsets[key] + KeyKind.STRING.width > mismatch) {
        break;
      }
      if (!isLongString(records, a, key)) {
        continue;
      }
      VectorView view = views[key];
      int position = positions[keyChunks[key]][index];
      long aStart = view.utf8Start(position);
      int column = payloadColumns[key];
      long bRow = rowNumber(records, b);
      MemorySegment ends = store.offsets(column);
      long bStart = ends.get(NativeLayouts.LE_LONG, bRow << 3);
      int order =
          compareBytes(
              view.data(),
              aStart,
              view.utf8End(position) - aStart,
              store.bytes(column),
              bStart,
              ends.get(NativeLayouts.LE_LONG, (bRow + 1) << 3) - bStart);
      if (order != 0) {
        return descending[key] ? -order : order;
      }
    }
    if (mismatch < 0) {
      return 0;
    }
    return Integer.compare(
        Byte.toUnsignedInt(records.get(ValueLayout.JAVA_BYTE, aAt + mismatch)),
        Byte.toUnsignedInt(records.get(ValueLayout.JAVA_BYTE, bAt + mismatch)));
  }

  /** Native {@code string_t} order: unsigned bytes of the shared prefix, then length. */
  static int compareBytes(
      MemorySegment a, long aStart, long aLength, MemorySegment b, long bStart, long bLength) {
    long mismatch =
        MemorySegment.mismatch(a, aStart, aStart + aLength, b, bStart, bStart + bLength);
    if (mismatch < 0) {
      return 0;
    }
    if (mismatch == aLength || mismatch == bLength) {
      return Long.compare(aLength, bLength);
    }
    return Integer.compare(
        Byte.toUnsignedInt(a.get(ValueLayout.JAVA_BYTE, aStart + mismatch)),
        Byte.toUnsignedInt(b.get(ValueLayout.JAVA_BYTE, bStart + mismatch)));
  }
}
