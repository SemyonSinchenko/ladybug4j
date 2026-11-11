package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Change 124, design D8: the five timestamp types are order keys encoded exactly as {@code INT64}
 * keys over their stored value. Pinned bytes, byte identity with {@code INT64}, the encoded order
 * against a {@code Long} reference with nulls, and native's {@code ORDER BY} over {@code
 * temporal-db}'s table {@code X}, captured through liblbug.
 */
class TimestampOrderKeysTest {

  private static final Path CAPTURES =
      Path.of("../fixtures/native-v49/node-scan/temporal-db/api-captures.json");
  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 30, new MemoryMetrics());

  private static final List<LogicalTypeId> TIMESTAMPS =
      List.of(
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ);

  /** Every timestamp type is an 8-byte signed key that is neither unsigned nor floating. */
  @Test
  void timestampTypesAreSignedEightByteKeys() {
    for (LogicalTypeId type : TIMESTAMPS) {
      assertEquals(ValueForm.FIXED_8, OrderKeys.formOf(type), type.name());
      assertEquals(ValueForm.FIXED_8, OrderKeys.formOf(LogicalType.of(type)), type.name());
      assertFalse(OrderKeys.unsignedKey(type), type.name());
      assertFalse(OrderKeys.floatingKey(type), type.name());
    }
    // INTERVAL belongs to change 125 and stays rejected.
    assertEquals(null, OrderKeys.formOf(LogicalTypeId.INTERVAL));
  }

  /** Spec scenario "Encoded keys are pinned", for the timestamp types. */
  @Test
  void encodedKeysArePinned() {
    List<Long> values = Arrays.asList(-1L, Long.MIN_VALUE, 1717200000000000L, null);
    String[] ascending = {
      "007fffffffffffffff", "000000000000000000", "00800619c8c8022000", "ffffffffffffffffff"
    };
    for (LogicalTypeId type : TIMESTAMPS) {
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
  }

  /** Spec scenario "Timestamp keys encode as INT64". */
  @Test
  void timestampKeysEncodeAsInt64() {
    Random random = new Random(124);
    List<Long> values = new ArrayList<>(Arrays.asList(Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE));
    values.add(null);
    for (int i = 0; i < 100; i++) {
      values.add(random.nextInt(8) == 0 ? null : random.nextLong());
    }
    for (boolean descending : new boolean[] {false, true}) {
      List<byte[]> int64 = encode(LogicalTypeId.INT64, descending, values);
      for (LogicalTypeId type : TIMESTAMPS) {
        List<byte[]> timestamp = encode(type, descending, values);
        for (int i = 0; i < values.size(); i++) {
          assertArrayEquals(
              int64.get(i), timestamp.get(i), type + " descending=" + descending + " " + i);
        }
      }
    }
  }

  /** Spec scenario "Encoded order equals the reference order", for the timestamp types. */
  @Test
  void encodedOrderEqualsTheReferenceOrder() {
    Random random = new Random(1240);
    for (LogicalTypeId type : TIMESTAMPS) {
      for (boolean descending : new boolean[] {false, true}) {
        List<Long> values = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
          values.add(random.nextInt(10) == 0 ? null : random.nextLong() >> random.nextInt(64));
        }
        List<Long> expected = new ArrayList<>(values);
        Comparator<Long> order = Comparator.nullsLast(Comparator.naturalOrder());
        expected.sort(descending ? order.reversed() : order);
        assertEquals(expected, sorted(type, descending, values), type + " desc=" + descending);
      }
    }
  }

  /**
   * Spec scenario "Timestamp keys": every row of table {@code X} sorted by its encoded key, in both
   * directions, is native's {@code ORDER BY} order, the null last ascending. The rows hold each
   * unit's {@code INT64} limits, values before and after the epoch, zero and a null.
   */
  @Test
  void encodedOrderEqualsNativeOrderBy() throws IOException {
    String text = Files.readString(CAPTURES);
    Map<String, LogicalTypeId> columns =
        Map.of(
            "ts", LogicalTypeId.TIMESTAMP,
            "sec", LogicalTypeId.TIMESTAMP_SEC,
            "ms", LogicalTypeId.TIMESTAMP_MS,
            "ns", LogicalTypeId.TIMESTAMP_NS,
            "tz", LogicalTypeId.TIMESTAMP_TZ);
    int checked = 0;
    for (Map.Entry<String, LogicalTypeId> column : columns.entrySet()) {
      List<long[]> ascending = rows(text, "order-by-X-" + column.getKey());
      List<long[]> descendingRows = rows(text, "order-by-X-" + column.getKey() + "-desc");
      assertEquals(8, ascending.size(), column.getKey());
      Map<Long, Long> valueById = new HashMap<>();
      List<Long> ids = new ArrayList<>();
      for (long[] row : ascending) {
        ids.add(row[0]);
        valueById.put(row[0], row.length == 1 ? null : row[1]);
      }
      ids.sort(null);
      boolean sawNull = false;
      boolean sawNegative = false;
      List<Long> values = new ArrayList<>();
      for (long id : ids) {
        Long value = valueById.get(id);
        sawNull |= value == null;
        sawNegative |= value != null && value < 0;
        values.add(value);
      }
      assertEquals(true, sawNull && sawNegative, column.getKey());
      for (boolean descending : new boolean[] {false, true}) {
        List<byte[]> keys = encode(column.getValue(), descending, values);
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < values.size(); i++) {
          order.add(i);
        }
        order.sort((a, b) -> Arrays.compareUnsigned(keys.get(a), keys.get(b)));
        List<Long> actual = new ArrayList<>();
        for (int i : order) {
          actual.add(ids.get(i));
        }
        List<Long> expected = new ArrayList<>();
        for (long[] row : descending ? descendingRows : ascending) {
          expected.add(row[0]);
        }
        assertEquals(expected, actual, column.getKey() + " descending=" + descending);
        checked++;
      }
    }
    assertEquals(10, checked);
  }

  /** The values sorted by their encoded keys, as unsigned bytes. */
  private static List<Long> sorted(LogicalTypeId type, boolean descending, List<Long> values) {
    List<byte[]> keys = encode(type, descending, values);
    List<Integer> order = new ArrayList<>();
    for (int i = 0; i < values.size(); i++) {
      order.add(i);
    }
    order.sort((a, b) -> Arrays.compareUnsigned(keys.get(a), keys.get(b)));
    List<Long> out = new ArrayList<>();
    for (int i : order) {
      out.add(values.get(i));
    }
    return out;
  }

  /**
   * The encoded keys of {@code values} (null for SQL NULL) of {@code type}, through the mapper's
   * form, signedness and floating choices.
   */
  private static List<byte[]> encode(LogicalTypeId type, boolean descending, List<Long> values) {
    List<byte[]> out = new ArrayList<>();
    try (MemoryScope scope = MemoryScope.create("timestamp-order-keys", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(values.size(), GOVERNOR, scope);
      try (ValueVector vector =
              ValueVector.allocate(
                  VectorLayout.fixedWidth(8, true), values.size(), state, GOVERNOR, scope);
          Arena arena = Arena.ofConfined()) {
        for (int row = 0; row < values.size(); row++) {
          Long value = values.get(row);
          if (value == null) {
            vector.setNull(row);
          } else {
            vector.setLong(row, value);
          }
        }
        vector.setBaseAndCount(0, values.size());
        OrderKeys keys =
            new OrderKeys(
                List.of(OrderKeys.formOf(LogicalType.of(type))),
                List.of(descending),
                List.of(OrderKeys.unsignedKey(type)),
                List.of(OrderKeys.floatingKey(type)),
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

  /**
   * The rows of capture {@code label} of shape {@code ["<id>", [<raw>, "<text>"]]} or {@code
   * ["<id>", null]}: {@code {id, raw}}, or {@code {id}} for a null cell.
   */
  private static List<long[]> rows(String text, String label) {
    int start = text.indexOf("\"" + label + "\": {", text.indexOf("\"results\""));
    if (start < 0) {
      throw new AssertionError("no capture " + label);
    }
    int rowsAt = text.indexOf("\"rows\"", start);
    int end = text.indexOf("\n  }", rowsAt);
    Matcher row =
        Pattern.compile(
                "\\[\\s*\"(-?\\d+)\",\\s*(?:null|\\[\\s*(-?\\d+),\\s*\"[^\"]*\"\\s*\\])\\s*\\]")
            .matcher(text.substring(rowsAt, end));
    List<long[]> out = new ArrayList<>();
    while (row.find()) {
      long id = Long.parseLong(row.group(1));
      out.add(
          row.group(2) == null ? new long[] {id} : new long[] {id, Long.parseLong(row.group(2))});
    }
    return out;
  }
}
