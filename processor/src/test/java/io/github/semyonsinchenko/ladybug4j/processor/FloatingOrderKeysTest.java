package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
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
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * {@code FLOAT} and {@code DOUBLE} order keys (change 122): native's encoding pinned byte for byte
 * for the special values, and the encoded order of every special value equal to native's {@code
 * ORDER BY} over {@code floats-db}'s table {@code S}, captured through liblbug.
 */
class FloatingOrderKeysTest {

  private static final Path CAPTURES =
      Path.of("../fixtures/native-v49/node-scan/floats-db/api-captures.json");

  @Test
  void encodedKeysArePinned() {
    assertArrayEquals(hex("000000000000000000"), encode(ValueForm.FIXED_8, -0.0, false));
    assertArrayEquals(hex("008000000000000000"), encode(ValueForm.FIXED_8, 0.0, false));
    assertArrayEquals(hex("00000fffffffffffff"), encode(ValueForm.FIXED_8, -1.0 / 0.0, false));
    // A NaN with the sign bit set is not < 0, so only its sign bit flips.
    assertArrayEquals(
        hex("007ff8000000000000"),
        encode(ValueForm.FIXED_8, Double.longBitsToDouble(0xfff8000000000000L), false));
    assertArrayEquals(
        hex("00fff8000000000000"),
        encode(ValueForm.FIXED_8, Double.longBitsToDouble(0x7ff8000000000000L), false));
    assertArrayEquals(hex("ff7fffffffffffffff"), encode(ValueForm.FIXED_8, 0.0, true));
    assertArrayEquals(hex("00bfc00000"), encode(ValueForm.FIXED_4, 1.5f, false));
    assertArrayEquals(hex("00403fffff"), encode(ValueForm.FIXED_4, -1.5f, false));
  }

  @Test
  void encodedOrderEqualsNativeOrderBy() throws IOException {
    String text = Files.readString(CAPTURES);
    List<String[]> table = rows(text, "full-projection-S", 3);
    for (boolean isFloat : new boolean[] {false, true}) {
      int column = isFloat ? 2 : 1;
      String suffix = isFloat ? "f" : "d";
      for (boolean descending : new boolean[] {false, true}) {
        List<String[]> nativeOrder =
            rows(text, "order-by-S-" + suffix + (descending ? "-desc" : ""), 2);
        List<String> expected = new ArrayList<>();
        for (String[] row : nativeOrder) {
          expected.add(row[0]);
        }
        List<String[]> encoded = new ArrayList<>();
        for (String[] row : table) {
          String bits = row[column];
          byte[] key =
              bits == null
                  ? nullKey(isFloat ? 5 : 9, descending)
                  : isFloat
                      ? encode(
                          ValueForm.FIXED_4,
                          Float.intBitsToFloat((int) Long.parseUnsignedLong(bits, 16)),
                          descending)
                      : encode(
                          ValueForm.FIXED_8,
                          Double.longBitsToDouble(Long.parseUnsignedLong(bits, 16)),
                          descending);
          encoded.add(new String[] {row[0], HexFormat.of().formatHex(key)});
        }
        encoded.sort((a, b) -> a[1].compareTo(b[1]));
        List<String> actual = new ArrayList<>();
        for (String[] row : encoded) {
          actual.add(row[0]);
        }
        assertEquals(expected, actual, suffix + " descending=" + descending);
      }
    }
  }

  private static byte[] nullKey(int bytes, boolean descending) {
    byte[] out = new byte[bytes];
    Arrays.fill(out, descending ? (byte) 0 : (byte) 0xFF);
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

  private static byte[] hex(String text) {
    return HexFormat.of().parseHex(text);
  }

  private static byte[] encode(ValueForm form, Object value, boolean descending) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("floating-order-keys", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(8, governor, scope);
      int width = form == ValueForm.FIXED_8 ? 8 : 4;
      try (ValueVector values =
              ValueVector.allocate(
                  VectorLayout.fixedWidth(width, true), 8, state, governor, scope);
          Arena arena = Arena.ofConfined()) {
        if (value instanceof Double d) {
          values.setDouble(0, d);
        } else {
          values.setFloat(0, (Float) value);
        }
        values.setBaseAndCount(0, 1);
        LogicalTypeId type = width == 8 ? LogicalTypeId.DOUBLE : LogicalTypeId.FLOAT;
        OrderKeys keys =
            new OrderKeys(
                List.of(form),
                List.of(descending),
                List.of(OrderKeys.unsignedKey(type)),
                List.of(OrderKeys.floatingKey(type)),
                new int[] {0});
        MemorySegment records = arena.allocate(keys.recordBytes(), 8);
        keys.encode(0, values.view(), new int[] {0}, 1, records, 0);
        return records.asSlice(0, keys.keyBytes()).toArray(ValueLayout.JAVA_BYTE);
      } finally {
        state.close();
      }
    }
  }
}
