package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The ORDER BY keys of every integer width: pinned bytes, the encoded order against a {@link
 * BigInteger} reference order with nulls, and the delta's {@code INT8} and {@code UINT64} orders. A
 * signed key flips its sign bit; an unsigned key keeps its bits.
 */
class IntegerOrderKeysTest {

  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 30, new MemoryMetrics());

  /** The encoded ascending keys of {@code values} (null for SQL NULL) of {@code type}. */
  private static List<byte[]> encode(LogicalTypeId type, boolean descending, Long... values) {
    List<byte[]> out = new ArrayList<>();
    try (MemoryScope scope = MemoryScope.create("integer-order-keys", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(values.length, GOVERNOR, scope);
      try (ValueVector vector =
          TestVectors.integers(state, GOVERNOR, scope, type.physicalType().width(), values)) {
        OrderKeys keys =
            new OrderKeys(
                List.of(OrderKeys.formOf(type)),
                List.of(descending),
                List.of(OrderKeys.unsignedKey(type)),
                new int[] {0});
        int[] positions = new int[values.length];
        for (int i = 0; i < positions.length; i++) {
          positions[i] = i;
        }
        try (Arena arena = Arena.ofConfined()) {
          MemorySegment records = arena.allocate((long) keys.recordBytes() * values.length, 8);
          keys.encode(0, vector.view(), positions, values.length, records, 0);
          for (int i = 0; i < values.length; i++) {
            out.add(
                records
                    .asSlice((long) i * keys.recordBytes(), keys.keyBytes())
                    .toArray(ValueLayout.JAVA_BYTE));
          }
        }
      } finally {
        state.close();
      }
    }
    return out;
  }

  private static byte[] hex(String text) {
    return HexFormat.of().parseHex(text);
  }

  private static void assertPinned(LogicalTypeId type, Long[] values, String... ascending) {
    List<byte[]> up = encode(type, false, values);
    List<byte[]> down = encode(type, true, values);
    for (int i = 0; i < values.length; i++) {
      byte[] expected = hex(ascending[i]);
      assertArrayEquals(expected, up.get(i), type + " ascending " + values[i]);
      byte[] complement = expected.clone();
      for (int b = 0; b < complement.length; b++) {
        complement[b] = (byte) ~complement[b];
      }
      assertArrayEquals(complement, down.get(i), type + " descending " + values[i]);
    }
  }

  @Test
  void encodedKeysArePinned() {
    assertPinned(
        LogicalTypeId.INT8, new Long[] {-128L, -1L, 127L, null}, "0000", "007f", "00ff", "ffff");
    assertPinned(
        LogicalTypeId.UINT8, new Long[] {0L, 200L, 255L, null}, "0000", "00c8", "00ff", "ffff");
    assertPinned(LogicalTypeId.INT16, new Long[] {-32768L, 1L, null}, "000000", "008001", "ffffff");
    assertPinned(
        LogicalTypeId.UINT16, new Long[] {0x8000L, 65535L, null}, "008000", "00ffff", "ffffff");
    assertPinned(
        LogicalTypeId.INT32,
        new Long[] {-1L, 2147483647L, null},
        "007fffffff",
        "00ffffffff",
        "ffffffffff");
    assertPinned(
        LogicalTypeId.UINT32,
        new Long[] {1L, 4294967295L, null},
        "0000000001",
        "00ffffffff",
        "ffffffffff");
    assertPinned(
        LogicalTypeId.UINT64,
        new Long[] {Long.MIN_VALUE, -1L, null},
        "008000000000000000",
        "00ffffffffffffffff",
        "ffffffffffffffffff");
    assertPinned(
        LogicalTypeId.SERIAL,
        new Long[] {0L, Long.MAX_VALUE, null},
        "008000000000000000",
        "00ffffffffffffffff",
        "ffffffffffffffffff");
  }

  @Test
  void integerWidthKeysOrderNumerically() {
    assertEquals(
        List.of(-128L, -1L, 0L, 127L), sorted(LogicalTypeId.INT8, false, 127L, -1L, -128L, 0L));
    assertEquals(
        List.of(127L, 0L, -1L, -128L), sorted(LogicalTypeId.INT8, true, 127L, -1L, -128L, 0L));
    assertEquals(
        List.of(0L, 1L, Long.MIN_VALUE, -1L),
        sorted(LogicalTypeId.UINT64, false, -1L, Long.MIN_VALUE, 1L, 0L));
    assertEquals(
        List.of(-1L, Long.MIN_VALUE, 1L, 0L),
        sorted(LogicalTypeId.UINT64, true, 1L, 0L, -1L, Long.MIN_VALUE));
  }

  @Test
  void encodedOrderEqualsTheReferenceOrderForEveryWidth() {
    Random random = new Random(121);
    for (LogicalTypeId type :
        List.of(
            LogicalTypeId.INT32,
            LogicalTypeId.INT16,
            LogicalTypeId.INT8,
            LogicalTypeId.SERIAL,
            LogicalTypeId.UINT64,
            LogicalTypeId.UINT32,
            LogicalTypeId.UINT16,
            LogicalTypeId.UINT8)) {
      boolean unsigned = type.name().startsWith("UINT");
      int bits = type.physicalType().width() * 8;
      for (boolean descending : new boolean[] {false, true}) {
        Long[] values = new Long[200];
        for (int i = 0; i < values.length; i++) {
          // Raw bit patterns reach both signs and every unsigned value above the sign bit.
          values[i] = random.nextInt(10) == 0 ? null : random.nextLong() >> (64 - bits);
        }
        List<Long> actual = sorted(type, descending, values);
        List<Long> expected = new ArrayList<>(Arrays.asList(values));
        Comparator<Long> byValue = Comparator.comparing(value -> exact(value, unsigned, bits));
        // Nulls sort last ascending and first descending, as native does.
        Comparator<Long> order = Comparator.nullsLast(byValue);
        expected.sort(descending ? order.reversed() : order);
        assertEquals(
            expected.stream().map(v -> v == null ? null : exact(v, unsigned, bits)).toList(),
            actual.stream().map(v -> v == null ? null : exact(v, unsigned, bits)).toList(),
            type + " descending=" + descending);
      }
    }
  }

  /** The exact value of a raw width-sized pattern, sign- or zero-extended. */
  private static BigInteger exact(long raw, boolean unsigned, int bits) {
    BigInteger value =
        BigInteger.valueOf(raw).and(BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE));
    return !unsigned && value.testBit(bits - 1)
        ? value.subtract(BigInteger.ONE.shiftLeft(bits))
        : value;
  }

  /** The values sorted by their encoded keys, as unsigned bytes. */
  private static List<Long> sorted(LogicalTypeId type, boolean descending, Long... values) {
    List<byte[]> keys = encode(type, descending, values);
    List<Integer> order = new ArrayList<>();
    for (int i = 0; i < values.length; i++) {
      order.add(i);
    }
    order.sort((a, b) -> Arrays.compareUnsigned(keys.get(a), keys.get(b)));
    return order.stream().map(i -> values[i]).toList();
  }
}
