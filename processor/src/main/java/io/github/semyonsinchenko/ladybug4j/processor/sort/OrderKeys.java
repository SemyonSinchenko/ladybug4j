package io.github.semyonsinchenko.ladybug4j.processor.sort;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.IntegerRanges;
import io.github.semyonsinchenko.ladybug4j.function.row.BooleanValues;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.function.row.Utf8Values;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

/**
 * The byte-comparable key records of an order-by, after native {@code OrderByKeyEncoder} ({@code
 * src/processor/operator/order_by/order_by_key_encoder.cpp}). A record holds every key in key
 * order, then the 8-byte little-endian row number of its row in the run. Each key is a null byte
 * ({@code 0x00} for a value; a null fills the key's whole width with {@code 0xFF}) followed by:
 *
 * <ul>
 *   <li>{@code BOOL}: one byte, 0 or 1;
 *   <li>{@code INT64}: 8 bytes, big-endian with the sign bit flipped;
 *   <li>{@code DATE}: 4 bytes, the int32 days big-endian with the sign bit flipped;
 *   <li>the timestamp types: the stored {@code INT64} value, encoded exactly as an {@code INT64}
 *       key; the key's logical type, not its bytes, tells them apart;
 *   <li>the other integer types and {@code SERIAL}: the type's byte width, big-endian, with the
 *       sign bit flipped for a signed type and unchanged for an unsigned one;
 *   <li>{@code DOUBLE} and {@code FLOAT} ({@code beyond-native}): 8 or 4 bytes, big-endian, in the
 *       total order of {@code Double.compare}: every NaN canonical, then all bits inverted when the
 *       sign bit is set, otherwise the sign bit flipped. Native inverts by {@code value < 0}
 *       instead, which puts -0.0 before -inf and a negative NaN among the negatives;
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
 * <p>Encoding is one owner call per key and batch: one value-form dispatch, then a primitive loop
 * over the batch's positions that calls the {@code OrderKeyDefinitions} normalization, with
 * word-sized big-endian stores and no allocation.
 *
 * <p>Lifetime: immutable plan configuration ({@code IMMUTABLE_PLAN}).
 */
public final class OrderKeys {

  /** The row-number suffix of every record. */
  static final int ROW_NUMBER_BYTES = 8;

  static final int STRING_PREFIX_BYTES = Utf8Values.ORDER_KEY_PREFIX_BYTES;

  /** The length byte of a string longer than its prefix. */
  static final int LONG_STRING = Utf8Values.ORDER_KEY_LONG_STRING;

  private static final ValueLayout.OfLong BE_LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN);

  /**
   * The value form of the order-key type {@code logical}, or {@code null} when it is not an
   * order-key type: {@code BOOL}, every integer type from {@code INT8} to {@code UINT64}, {@code
   * SERIAL}, {@code INT128}, {@code UINT128}, {@code DECIMAL} (the form of its physical type),
   * {@code INTERVAL}, {@code DOUBLE}, {@code FLOAT}, {@code DATE}, the timestamp types and {@code
   * STRING}.
   */
  public static ValueForm formOf(LogicalType logical) {
    if (logical.id() == LogicalTypeId.DECIMAL) {
      return ValueForm.of(VectorLayout.forPhysicalType(logical.physicalType()));
    }
    return formOf(logical.id());
  }

  /** {@link #formOf(LogicalType)} of a type without parameters; {@code null} for a decimal. */
  public static ValueForm formOf(LogicalTypeId type) {
    // A UUID orders as its stored signed INT128, whose flipped top bit gives text order.
    if (type == LogicalTypeId.INT128
        || type == LogicalTypeId.UINT128
        || type == LogicalTypeId.UUID
        || type == LogicalTypeId.INTERVAL) {
      return ValueForm.FIXED_16;
    }
    if (type == LogicalTypeId.BOOL) {
      return ValueForm.BOOLEAN;
    }
    if (type == LogicalTypeId.DOUBLE) {
      return ValueForm.FIXED_8;
    }
    if (type == LogicalTypeId.FLOAT) {
      return ValueForm.FIXED_4;
    }
    if (FunctionRegistry.isKernelInteger(type)) {
      return switch (type.physicalType().width()) {
        case Long.BYTES -> ValueForm.FIXED_8;
        case Integer.BYTES -> ValueForm.FIXED_4;
        case Short.BYTES -> ValueForm.FIXED_2;
        default -> ValueForm.FIXED_1;
      };
    }
    if (type == LogicalTypeId.DATE) {
      return ValueForm.FIXED_4;
    }
    if (TimestampText.isTimestamp(type)) {
      // The five timestamp types are physical INT64 and order numerically over the stored value.
      return ValueForm.FIXED_8;
    }
    // BLOB and JSON order as unsigned bytes, as STRING does.
    if (type == LogicalTypeId.STRING || type == LogicalTypeId.BLOB || type == LogicalTypeId.JSON) {
      return ValueForm.UTF8;
    }
    return null;
  }

  /** Whether the order-key type {@code type} is {@code DOUBLE} or {@code FLOAT}. */
  public static boolean floatingKey(LogicalTypeId type) {
    return FunctionRegistry.isFloating(type);
  }

  /** Whether the order-key type {@code type} encodes its normalized interval key. */
  public static boolean intervalKey(LogicalTypeId type) {
    return type == LogicalTypeId.INTERVAL;
  }

  /** Whether the order-key type {@code type} orders as unsigned values. */
  public static boolean unsignedKey(LogicalTypeId type) {
    return (FunctionRegistry.isKernelInteger(type) || type == LogicalTypeId.UINT128)
        && IntegerRanges.unsigned(type);
  }

  /**
   * The encoded bytes of one order key of {@code form}.
   *
   * @throws IllegalArgumentException for a value form with no order key
   */
  public static int orderKeyBytes(ValueForm form) {
    return switch (form) {
      case BOOLEAN -> 2;
      case FIXED_8 -> 9;
      case FIXED_4 -> 5;
      case FIXED_2 -> 3;
      case FIXED_1 -> 2;
      case FIXED_16 -> 17;
      case UTF8 -> 1 + STRING_PREFIX_BYTES + 1;
      case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no order key for " + form);
    };
  }

  private final ValueForm[] forms;
  private final boolean[] descending;
  private final boolean[] unsigned;
  private final boolean[] floating;
  private final boolean[] interval;
  private final int[] offsets;
  private final int[] payloadColumns;
  private final int[] stringKeys;
  private final int keyBytes;
  private final int recordBytes;

  /**
   * @param payloadColumns each key's column in the run's payload buffer, where long strings are
   *     read for a full comparison
   */
  public OrderKeys(List<ValueForm> forms, List<Boolean> descending, int[] payloadColumns) {
    this(forms, descending, java.util.Collections.nCopies(forms.size(), false), payloadColumns);
  }

  /**
   * @param unsigned whether each key orders as unsigned values
   * @param payloadColumns each key's column in the run's payload buffer, where long strings are
   *     read for a full comparison
   */
  public OrderKeys(
      List<ValueForm> forms,
      List<Boolean> descending,
      List<Boolean> unsigned,
      int[] payloadColumns) {
    this(
        forms,
        descending,
        unsigned,
        java.util.Collections.nCopies(forms.size(), false),
        payloadColumns);
  }

  /**
   * @param unsigned whether each key orders as unsigned values
   * @param floating whether each key is a {@code DOUBLE} ({@code FIXED_8}) or {@code FLOAT} ({@code
   *     FIXED_4}) key, encoded in the total order of {@code Double.compare}
   * @param payloadColumns each key's column in the run's payload buffer, where long strings are
   *     read for a full comparison
   */
  public OrderKeys(
      List<ValueForm> forms,
      List<Boolean> descending,
      List<Boolean> unsigned,
      List<Boolean> floating,
      int[] payloadColumns) {
    this(
        forms,
        descending,
        unsigned,
        floating,
        java.util.Collections.nCopies(forms.size(), false),
        payloadColumns);
  }

  /**
   * @param unsigned whether each key orders as unsigned values
   * @param floating whether each key is a {@code DOUBLE} or {@code FLOAT} key
   * @param interval whether each key is an {@code INTERVAL} ({@code FIXED_16}) key, encoded by its
   *     normalized key, so equal values of different spelling encode alike
   * @param payloadColumns each key's column in the run's payload buffer, where long strings are
   *     read for a full comparison
   */
  public OrderKeys(
      List<ValueForm> forms,
      List<Boolean> descending,
      List<Boolean> unsigned,
      List<Boolean> floating,
      List<Boolean> interval,
      int[] payloadColumns) {
    if (forms.isEmpty()
        || forms.size() != descending.size()
        || forms.size() != unsigned.size()
        || forms.size() != floating.size()
        || forms.size() != interval.size()) {
      throw new IllegalArgumentException("one direction and signedness per order key");
    }
    if (payloadColumns.length != forms.size()) {
      throw new IllegalArgumentException("one payload column per order key");
    }
    this.forms = forms.toArray(ValueForm[]::new);
    this.descending = new boolean[forms.size()];
    this.unsigned = new boolean[forms.size()];
    this.floating = new boolean[forms.size()];
    this.interval = new boolean[forms.size()];
    this.offsets = new int[forms.size()];
    this.payloadColumns = payloadColumns.clone();
    int bytes = 0;
    int strings = 0;
    for (int k = 0; k < this.forms.length; k++) {
      this.descending[k] = descending.get(k);
      this.unsigned[k] = unsigned.get(k);
      this.floating[k] = floating.get(k);
      this.interval[k] = interval.get(k);
      if (this.floating[k]
          && this.forms[k] != ValueForm.FIXED_8
          && this.forms[k] != ValueForm.FIXED_4) {
        throw new IllegalArgumentException("a floating order key is FIXED_8 or FIXED_4");
      }
      offsets[k] = bytes;
      bytes += orderKeyBytes(this.forms[k]);
      strings += this.forms[k] == ValueForm.UTF8 ? 1 : 0;
    }
    this.stringKeys = new int[strings];
    int s = 0;
    for (int k = 0; k < this.forms.length; k++) {
      if (this.forms[k] == ValueForm.UTF8) {
        stringKeys[s++] = k;
      }
    }
    this.keyBytes = bytes;
    this.recordBytes = bytes + ROW_NUMBER_BYTES;
  }

  int keyCount() {
    return forms.length;
  }

  ValueForm form(int key) {
    return forms[key];
  }

  boolean descending(int key) {
    return descending[key];
  }

  boolean unsigned(int key) {
    return unsigned[key];
  }

  boolean floating(int key) {
    return floating[key];
  }

  boolean interval(int key) {
    return interval[key];
  }

  /** The byte offset of {@code key} inside a record. */
  public int offset(int key) {
    return offsets[key];
  }

  /** The bytes of every key; a record's row number follows them. */
  public int keyBytes() {
    return keyBytes;
  }

  public int recordBytes() {
    return recordBytes;
  }

  int stringKeyCount() {
    return stringKeys.length;
  }

  int stringKey(int index) {
    return stringKeys[index];
  }

  /** The row number stored in record {@code record}. */
  public long rowNumber(MemorySegment records, long record) {
    return records.get(NativeLayouts.LE_LONG, record * recordBytes + keyBytes);
  }

  void setRowNumber(MemorySegment records, long record, long row) {
    records.set(NativeLayouts.LE_LONG, record * recordBytes + keyBytes, row);
  }

  /** Whether string key {@code key} of record {@code record} is longer than its prefix. */
  public boolean isLongString(MemorySegment records, long record, int key) {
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
  public void encode(
      int key, VectorView view, int[] positions, int count, MemorySegment records, long first) {
    long stride = recordBytes;
    long at = first * stride + offsets[key];
    boolean desc = descending[key];
    switch (forms[key]) {
      case BOOLEAN ->
          BooleanValues.encodeOrderKeys(view, positions, count, records, at, stride, desc);
      case FIXED_8, FIXED_4, FIXED_2, FIXED_1 -> {
        if (floating[key]) {
          FixedWidthValues.encodeFloatingOrderKeys(
              forms[key], view, positions, count, records, at, stride, desc);
        } else {
          FixedWidthValues.encodeOrderKeys(
              forms[key], unsigned[key], view, positions, count, records, at, stride, desc);
        }
      }
      case FIXED_16 -> {
        if (interval[key]) {
          FixedWidthValues.encodeIntervalOrderKeys(
              view, positions, count, records, at, stride, desc);
        } else {
          FixedWidthValues.encodeOrderKeys(
              forms[key], unsigned[key], view, positions, count, records, at, stride, desc);
        }
      }
      case UTF8 -> Utf8Values.encodeOrderKeys(view, positions, count, records, at, stride, desc);
      // The constructor admits only order-key forms; nested values are payloads, never keys.
      case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalStateException("unreachable order-key form " + forms[key]);
    }
  }

  /** Whether the first key has the top-k boundary pre-filter: an 8-, 4-, 2- or 1-byte key. */
  public boolean firstKeyPrefilters() {
    return switch (forms[0]) {
      case FIXED_8, FIXED_4, FIXED_2, FIXED_1 -> true;
      case FIXED_16, BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION -> false;
    };
  }

  /**
   * Compacts {@code positions[0, count)} of {@code view}, the first key's values, to the rows whose
   * first key orders at or before that of record {@code boundary} of {@code records}, and returns
   * how many it kept ({@link FixedWidthValues#keepOrderKeysAtMost}). Requires {@link
   * #firstKeyPrefilters}.
   */
  public int keepFirstKeysAtMost(
      VectorView view, int[] positions, int count, MemorySegment records, long boundary) {
    return FixedWidthValues.keepOrderKeysAtMost(
        forms[0],
        unsigned[0],
        floating[0],
        view,
        positions,
        count,
        records,
        boundary * recordBytes + offsets[0],
        descending[0]);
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
      if (mismatch >= 0 && offsets[key] + orderKeyBytes(ValueForm.UTF8) > mismatch) {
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
      long aStart = Utf8Values.start(aEnds, aRow);
      long bStart = Utf8Values.start(bEnds, bRow);
      int order =
          compareBytes(
              aStore.bytes(column),
              aStart,
              Utf8Values.length(aEnds, aRow),
              bStore.bytes(column),
              bStart,
              Utf8Values.length(bEnds, bRow));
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
      if (mismatch >= 0 && offsets[key] + orderKeyBytes(ValueForm.UTF8) > mismatch) {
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
      long bStart = Utf8Values.start(ends, bRow);
      int order =
          compareBytes(
              view.data(),
              aStart,
              view.utf8End(position) - aStart,
              store.bytes(column),
              bStart,
              Utf8Values.length(ends, bRow));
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
