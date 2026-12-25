package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The {@code INT128}, {@code UINT128} and {@code DECIMAL} order keys. The 128-bit keys encode the
 * big-endian high word, sign-flipped for {@code INT128}, then the low word; a decimal encodes as
 * the integer of its physical width. Pinned bytes, the encoded order against a {@link BigInteger}
 * reference with nulls, and native's {@code ORDER BY} over {@code exact-db}'s table {@code X},
 * captured through liblbug.
 */
class ExactOrderKeysTest {

  private static final Path CAPTURES =
      Path.of("../fixtures/native-v49/node-scan/exact-db/api-captures.json");
  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 30, new MemoryMetrics());
  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);

  /** Spec scenario "Encoded keys are pinned", for the exact numeric types. */
  @Test
  void encodedKeysArePinned() {
    LogicalType int128 = LogicalType.of(LogicalTypeId.INT128);
    LogicalType uint128 = LogicalType.of(LogicalTypeId.UINT128);
    assertPinned(
        int128,
        Arrays.asList(BigInteger.ONE.negate(), TWO_64, null),
        "007fffffffffffffffffffffffffffffff",
        "0080000000000000010000000000000000",
        "ffffffffffffffffffffffffffffffffff");
    assertPinned(
        uint128,
        Arrays.asList(BigInteger.ZERO, TWO_128.subtract(BigInteger.ONE), null),
        "0000000000000000000000000000000000",
        "00ffffffffffffffffffffffffffffffff",
        "ffffffffffffffffffffffffffffffffff");
    // A DECIMAL(4, 2) -0.01 is the INT16 -1; a DECIMAL(38, 10) -0.0000000001 the INT128 -1.
    assertPinned(LogicalType.decimal(4, 2), Arrays.asList(BigInteger.ONE.negate()), "007fff");
    assertPinned(
        LogicalType.decimal(38, 10),
        Arrays.asList(BigInteger.ONE.negate()),
        "007fffffffffffffffffffffffffffffff");
  }

  /** Spec scenario "Encoded order equals the reference order", for the exact numeric types. */
  @Test
  void encodedOrderEqualsTheReferenceOrder() {
    Random random = new Random(123);
    for (LogicalType type :
        List.of(
            LogicalType.of(LogicalTypeId.INT128),
            LogicalType.of(LogicalTypeId.UINT128),
            LogicalType.decimal(4, 2),
            LogicalType.decimal(9, 3),
            LogicalType.decimal(18, 4),
            LogicalType.decimal(38, 10))) {
      int bits = type.physicalType().width() * 8;
      boolean unsigned = type.id() == LogicalTypeId.UINT128;
      for (boolean descending : new boolean[] {false, true}) {
        List<BigInteger> values = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
          if (random.nextInt(10) == 0) {
            values.add(null);
            continue;
          }
          // Raw patterns reach both signs, both words and the values that share one word.
          BigInteger raw = new BigInteger(bits, random);
          if (random.nextInt(4) == 0) {
            raw = raw.and(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE));
          }
          values.add(
              unsigned || !raw.testBit(bits - 1)
                  ? raw
                  : raw.subtract(BigInteger.ONE.shiftLeft(bits)));
        }
        List<BigInteger> expected = new ArrayList<>(values);
        Comparator<BigInteger> order = Comparator.nullsLast(Comparator.naturalOrder());
        expected.sort(descending ? order.reversed() : order);
        assertEquals(
            expected, sorted(type, descending, values), type + " descending=" + descending);
      }
    }
  }

  /**
   * Spec scenario "Exact numeric keys": every row of table {@code X} sorted by its encoded key, in
   * both directions, is native's {@code ORDER BY} order, the null last ascending.
   */
  @Test
  void encodedOrderEqualsNativeOrderBy() throws IOException {
    String text = Files.readString(CAPTURES);
    List<String[]> table = rows(text, "full-projection-X", 5);
    String[] columns = {"h", "u", "d4", "d38"};
    LogicalType[] types = {
      LogicalType.of(LogicalTypeId.INT128),
      LogicalType.of(LogicalTypeId.UINT128),
      LogicalType.decimal(4, 1),
      LogicalType.decimal(38, 10)
    };
    int checked = 0;
    for (int c = 0; c < columns.length; c++) {
      List<BigInteger> values = new ArrayList<>();
      for (String[] row : table) {
        values.add(row[c + 1] == null ? null : exact(types[c], row[c + 1]));
      }
      for (boolean descending : new boolean[] {false, true}) {
        List<String> expected = new ArrayList<>();
        for (String[] row :
            rows(text, "order-by-X-" + columns[c] + (descending ? "-desc" : ""), 2)) {
          expected.add(row[0]);
        }
        List<byte[]> keys = encode(types[c], descending, values);
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < table.size(); i++) {
          order.add(i);
        }
        order.sort((a, b) -> Arrays.compareUnsigned(keys.get(a), keys.get(b)));
        List<String> actual = new ArrayList<>();
        for (int i : order) {
          actual.add(table.get(i)[0]);
        }
        assertEquals(expected, actual, columns[c] + " descending=" + descending);
        checked++;
      }
    }
    assertEquals(8, checked);
  }

  private static BigInteger exact(LogicalType type, String text) {
    return type.id() == LogicalTypeId.DECIMAL
        ? new BigDecimal(text)
            .setScale(((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale())
            .unscaledValue()
        : new BigInteger(text);
  }

  private static void assertPinned(LogicalType type, List<BigInteger> values, String... ascending) {
    List<byte[]> up = encode(type, false, values);
    List<byte[]> down = encode(type, true, values);
    for (int i = 0; i < values.size(); i++) {
      byte[] expected = HexFormat.of().parseHex(ascending[i]);
      assertArrayEquals(expected, up.get(i), type + " ascending " + values.get(i));
      byte[] complement = expected.clone();
      for (int b = 0; b < complement.length; b++) {
        complement[b] = (byte) ~complement[b];
      }
      assertArrayEquals(complement, down.get(i), type + " descending " + values.get(i));
    }
  }

  /** The values sorted by their encoded keys, as unsigned bytes. */
  private static List<BigInteger> sorted(
      LogicalType type, boolean descending, List<BigInteger> values) {
    List<byte[]> keys = encode(type, descending, values);
    List<Integer> order = new ArrayList<>();
    for (int i = 0; i < values.size(); i++) {
      order.add(i);
    }
    order.sort((a, b) -> Arrays.compareUnsigned(keys.get(a), keys.get(b)));
    return order.stream().map(values::get).toList();
  }

  /** The encoded keys of {@code values} (null for SQL NULL) of {@code type}. */
  private static List<byte[]> encode(
      LogicalType type, boolean descending, List<BigInteger> values) {
    List<byte[]> out = new ArrayList<>();
    int width = type.physicalType().width();
    try (MemoryScope scope = MemoryScope.create("exact-order-keys", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(values.size(), GOVERNOR, scope);
      try (ValueVector vector =
              ValueVector.allocate(
                  VectorLayout.fixedWidth(width, true), values.size(), state, GOVERNOR, scope);
          Arena arena = Arena.ofConfined()) {
        for (int row = 0; row < values.size(); row++) {
          BigInteger value = values.get(row);
          if (value == null) {
            vector.setNull(row);
            continue;
          }
          switch (width) {
            case 16 -> vector.setInt128(row, value.longValue(), value.shiftRight(64).longValue());
            case 8 -> vector.setLong(row, value.longValue());
            case 4 -> vector.setInt(row, value.intValue());
            default -> vector.setShort(row, value.shortValue());
          }
        }
        vector.setBaseAndCount(0, values.size());
        OrderKeys keys =
            new OrderKeys(
                List.of(OrderKeys.formOf(type)),
                List.of(descending),
                List.of(OrderKeys.unsignedKey(type.id())),
                new int[] {0});
        int[] positions = new int[values.size()];
        for (int i = 0; i < positions.length; i++) {
          positions[i] = i;
        }
        MemorySegment records = arena.allocate((long) keys.recordBytes() * values.size(), 8);
        keys.encode(0, vector.view(), positions, values.size(), records, 0);
        for (int i = 0; i < values.size(); i++) {
          out.add(
              records
                  .asSlice((long) i * keys.recordBytes(), keys.keyBytes())
                  .toArray(ValueLayout.JAVA_BYTE));
        }
      } finally {
        state.close();
      }
    }
    return out;
  }

  /** The {@code [id, value...]} rows of capture {@code label}; JSON null is Java null. */
  private static List<String[]> rows(String text, String label, int width) {
    int start = text.indexOf("\"" + label + "\"", text.indexOf("\"results\""));
    int rowsAt = text.indexOf("\"rows\"", start);
    int end = text.indexOf("\n  }", rowsAt);
    Matcher row = Pattern.compile("\\[([^\\[\\]]*)\\]").matcher(text.substring(rowsAt, end));
    List<String[]> out = new ArrayList<>();
    while (row.find()) {
      String[] fields = row.group(1).split(",");
      if (fields.length != width) {
        continue;
      }
      String[] values = new String[width];
      for (int i = 0; i < width; i++) {
        String field = fields[i].trim();
        values[i] = field.equals("null") ? null : field.replace("\"", "");
      }
      out.add(values);
    }
    return out;
  }
}
