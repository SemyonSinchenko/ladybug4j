package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The encoded ORDER BY key bytes are pinned (order-by scenario "Encoded keys are pinned"): a value,
 * an extreme and a null of every order-key type, ascending and descending, and strings of 0, 11,
 * 12, 13 and 20 bytes. Descending bytes are the bitwise complement of ascending bytes.
 */
class OrderKeysGoldenTest {

  private static final int CASES = 3;

  @Test
  void everyOrderKeyTypeEncodesThePinnedBytes() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("order-key-golden", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(8, governor, scope);
      try {
        assertBool(state, governor, scope);
        assertInt64(state, governor, scope);
        assertDate(state, governor, scope);
        assertStrings(state, governor, scope);
      } finally {
        state.close();
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void admissionIsBoolTheIntegerTypesDecimalsDateAndString() {
    assertEquals(ValueForm.BOOLEAN, OrderKeys.formOf(LogicalTypeId.BOOL));
    assertEquals(ValueForm.FIXED_8, OrderKeys.formOf(LogicalTypeId.INT64));
    assertEquals(ValueForm.FIXED_4, OrderKeys.formOf(LogicalTypeId.DATE));
    assertEquals(ValueForm.UTF8, OrderKeys.formOf(LogicalTypeId.STRING));
    // Every integer width and SERIAL; other types stay rejected.
    assertEquals(ValueForm.FIXED_4, OrderKeys.formOf(LogicalTypeId.INT32));
    assertEquals(ValueForm.FIXED_8, OrderKeys.formOf(LogicalTypeId.SERIAL));
    assertEquals(ValueForm.FIXED_2, OrderKeys.formOf(LogicalTypeId.UINT16));
    assertEquals(ValueForm.FIXED_1, OrderKeys.formOf(LogicalTypeId.INT8));
    // The 128-bit types are FIXED_16 keys and a decimal the key of its physical type.
    assertEquals(ValueForm.FIXED_16, OrderKeys.formOf(LogicalTypeId.INT128));
    assertEquals(ValueForm.FIXED_16, OrderKeys.formOf(LogicalTypeId.UINT128));
    assertEquals(ValueForm.FIXED_2, OrderKeys.formOf(LogicalType.decimal(4, 2)));
    assertEquals(ValueForm.FIXED_16, OrderKeys.formOf(LogicalType.decimal(38, 10)));
    assertEquals(17, OrderKeys.orderKeyBytes(ValueForm.FIXED_16));
    // INTERVAL is a FIXED_16 key that encodes its normalized key.
    assertEquals(ValueForm.FIXED_16, OrderKeys.formOf(LogicalTypeId.INTERVAL));
    assertEquals(true, OrderKeys.intervalKey(LogicalTypeId.INTERVAL));
    assertEquals(false, OrderKeys.intervalKey(LogicalTypeId.INT128));
    assertEquals(false, OrderKeys.unsignedKey(LogicalTypeId.INTERVAL));
    // The floating types are FIXED_8 and FIXED_4 keys with their own normalization.
    assertEquals(ValueForm.FIXED_8, OrderKeys.formOf(LogicalTypeId.DOUBLE));
    assertEquals(ValueForm.FIXED_4, OrderKeys.formOf(LogicalTypeId.FLOAT));
    // A decimal's form needs its precision.
    assertEquals(null, OrderKeys.formOf(LogicalTypeId.DECIMAL));
    assertEquals(2, OrderKeys.orderKeyBytes(ValueForm.BOOLEAN));
    assertEquals(9, OrderKeys.orderKeyBytes(ValueForm.FIXED_8));
    assertEquals(5, OrderKeys.orderKeyBytes(ValueForm.FIXED_4));
    assertEquals(14, OrderKeys.orderKeyBytes(ValueForm.UTF8));
  }

  /**
   * Nested payload support admits no nested order key (scenario "Nested key stays unsupported"):
   * the mapper's order-key check sees no form for any nested type, and the key records, which the
   * mapper builds before any sort state, reject every nested form.
   */
  @Test
  void nestedValuesAreNeverOrderKeys() {
    for (LogicalTypeId nested :
        List.of(
            LogicalTypeId.LIST,
            LogicalTypeId.ARRAY,
            LogicalTypeId.STRUCT,
            LogicalTypeId.MAP,
            LogicalTypeId.UNION)) {
      assertNull(OrderKeys.formOf(nested), nested.name());
    }
    for (ValueForm form :
        List.of(ValueForm.LIST, ValueForm.FIXED_LIST, ValueForm.STRUCT, ValueForm.DENSE_UNION)) {
      assertThrows(IllegalArgumentException.class, () -> OrderKeys.orderKeyBytes(form));
      assertThrows(
          IllegalArgumentException.class,
          () -> new OrderKeys(List.of(ValueForm.FIXED_8, form), List.of(false, true), new int[2]));
    }
  }

  private void assertBool(DataChunkState state, MemoryGovernor governor, MemoryScope scope) {
    try (ValueVector values =
        ValueVector.allocate(VectorLayout.booleanLayout(true), 8, state, governor, scope)) {
      values.setBoolean(0, true);
      values.setBoolean(1, false);
      values.setNull(2);
      values.setBaseAndCount(0, CASES);
      byte[][] ascending = {{0x00, 0x01}, {0x00, 0x00}, {(byte) 0xFF, (byte) 0xFF}};
      assertEncoded(ValueForm.BOOLEAN, values, ascending, governor, scope);
    }
  }

  private void assertInt64(DataChunkState state, MemoryGovernor governor, MemoryScope scope) {
    try (ValueVector values =
        ValueVector.allocate(VectorLayout.fixedWidth(8, true), 8, state, governor, scope)) {
      values.setLong(0, 42);
      values.setLong(1, Long.MAX_VALUE);
      values.setNull(2);
      values.setBaseAndCount(0, CASES);
      byte[][] ascending = {int64(42, false), int64(Long.MAX_VALUE, false), nullBytes(9)};
      assertEncoded(ValueForm.FIXED_8, values, ascending, governor, scope);
    }
  }

  private void assertDate(DataChunkState state, MemoryGovernor governor, MemoryScope scope) {
    try (ValueVector values =
        ValueVector.allocate(VectorLayout.fixedWidth(4, true), 8, state, governor, scope)) {
      values.setInt(0, 42);
      values.setInt(1, Integer.MAX_VALUE);
      values.setNull(2);
      values.setBaseAndCount(0, CASES);
      byte[][] ascending = {int32(42, false), int32(Integer.MAX_VALUE, false), nullBytes(5)};
      assertEncoded(ValueForm.FIXED_4, values, ascending, governor, scope);
    }
  }

  private void assertStrings(DataChunkState state, MemoryGovernor governor, MemoryScope scope) {
    for (int length : new int[] {0, 11, 12, 13, 20}) {
      byte[] value = new byte[length];
      for (int i = 0; i < length; i++) {
        value[i] = (byte) ('a' + i);
      }
      try (ValueVector values =
          ValueVector.allocate(VectorLayout.utf8(true), 8, state, governor, scope)) {
        values.appendUtf8(0, value);
        values.setNull(1);
        values.setBaseAndCount(0, 2);
        byte[][] expected = {string(value), nullBytes(14)};
        assertEncoded(ValueForm.UTF8, values, expected, governor, scope);
      }
    }
  }

  private void assertEncoded(
      ValueForm form,
      ValueVector values,
      byte[][] ascending,
      MemoryGovernor governor,
      MemoryScope scope) {
    int count = ascending.length;
    for (boolean descending : new boolean[] {false, true}) {
      OrderKeys keys = new OrderKeys(List.of(form), List.of(descending), new int[] {0});
      int recordBytes = keys.recordBytes();
      try (Arena arena = Arena.ofConfined()) {
        MemorySegment records = arena.allocate((long) recordBytes * count, 8);
        int[] positions = new int[count];
        for (int i = 0; i < count; i++) {
          positions[i] = i;
        }
        keys.encode(0, values.view(), positions, count, records, 0);
        for (int i = 0; i < count; i++) {
          byte[] actual =
              records
                  .asSlice((long) i * recordBytes, keys.keyBytes())
                  .toArray(ValueLayout.JAVA_BYTE);
          byte[] expected = descending ? complement(ascending[i]) : ascending[i];
          assertArrayEquals(expected, actual, form + " descending=" + descending + " case " + i);
        }
      }
    }
  }

  private static byte[] int64(long value, boolean descending) {
    byte[] out = new byte[9];
    out[0] = descending ? (byte) 0xFF : 0;
    long normalized = (value ^ Long.MIN_VALUE) ^ (descending ? -1L : 0L);
    ByteBuffer.wrap(out, 1, 8).order(ByteOrder.BIG_ENDIAN).putLong(normalized);
    return out;
  }

  private static byte[] int32(int value, boolean descending) {
    byte[] out = new byte[5];
    out[0] = descending ? (byte) 0xFF : 0;
    int normalized = (value ^ Integer.MIN_VALUE) ^ (descending ? -1 : 0);
    ByteBuffer.wrap(out, 1, 4).order(ByteOrder.BIG_ENDIAN).putInt(normalized);
    return out;
  }

  private static byte[] string(byte[] value) {
    byte[] out = new byte[14];
    System.arraycopy(value, 0, out, 1, Math.min(value.length, 12));
    out[13] = (byte) Math.min(value.length, 13);
    return out;
  }

  private static byte[] nullBytes(int width) {
    byte[] out = new byte[width];
    java.util.Arrays.fill(out, (byte) 0xFF);
    return out;
  }

  private static byte[] complement(byte[] value) {
    byte[] out = new byte[value.length];
    for (int i = 0; i < value.length; i++) {
      out[i] = (byte) ~value[i];
    }
    return out;
  }
}
