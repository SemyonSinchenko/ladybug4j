package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The top-k boundary pre-filter against the encoded keys it stands in for: for every fixed-width
 * key form, signedness, floating flag and direction, with nulls, ties, NaN, signed zeros and
 * extremes, over a sliced view and gapped positions, the filter keeps exactly the rows whose
 * encoded first key is at most the boundary's, in their order.
 */
class OrderKeysPrefilterTest {

  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 30, new MemoryMetrics());
  private static final int ROWS = 400;
  private static final int SLICE = 7;

  @Test
  void keepsExactlyTheRowsWhoseEncodedFirstKeyIsAtMostTheBoundary() {
    Random random = new Random(135_13);
    for (int width : new int[] {8, 4, 2, 1}) {
      for (boolean floating : new boolean[] {false, true}) {
        if (floating && width < 4) {
          continue;
        }
        for (boolean unsigned : new boolean[] {false, true}) {
          if (floating && unsigned) {
            continue;
          }
          for (boolean descending : new boolean[] {false, true}) {
            check(width, floating, unsigned, descending, random);
          }
        }
      }
    }
  }

  @Test
  void onlyFixedWidthFirstKeysPrefilter() {
    assertTrue(keys(ValueForm.FIXED_8, false, false, false).firstKeyPrefilters());
    assertTrue(keys(ValueForm.FIXED_1, false, true, true).firstKeyPrefilters());
    assertFalse(keys(ValueForm.UTF8, false, false, false).firstKeyPrefilters());
    assertFalse(keys(ValueForm.FIXED_16, false, false, false).firstKeyPrefilters());
    assertFalse(keys(ValueForm.BOOLEAN, false, false, false).firstKeyPrefilters());
  }

  private static void check(
      int width, boolean floating, boolean unsigned, boolean descending, Random random) {
    String name =
        "width "
            + width
            + (floating ? " floating" : unsigned ? " unsigned" : " signed")
            + (descending ? " desc" : " asc");
    ValueForm form =
        switch (width) {
          case 8 -> ValueForm.FIXED_8;
          case 4 -> ValueForm.FIXED_4;
          case 2 -> ValueForm.FIXED_2;
          default -> ValueForm.FIXED_1;
        };
    Long[] values = new Long[ROWS + SLICE];
    long[] pool = pool(width, floating);
    for (int i = 0; i < values.length; i++) {
      values[i] = random.nextInt(10) == 0 ? null : pool[random.nextInt(pool.length)];
    }
    OrderKeys keys = keys(form, floating, unsigned, descending);
    try (MemoryScope scope = MemoryScope.create("prefilter", ScopeRole.WORKER);
        Arena arena = Arena.ofConfined()) {
      DataChunkState state = DataChunkState.create(values.length, GOVERNOR, scope);
      try (ValueVector parent = TestVectors.integers(state, GOVERNOR, scope, width, values);
          ValueVector sliced = parent.slice(SLICE, ROWS)) {
        VectorView view = sliced.view();
        int[] all = new int[ROWS];
        for (int i = 0; i < ROWS; i++) {
          all[i] = i;
        }
        MemorySegment records = arena.allocate((long) keys.recordBytes() * ROWS, 8);
        keys.encode(0, view, all, ROWS, records, 0);
        int keyBytes = OrderKeys.orderKeyBytes(form);
        for (int boundary = 0; boundary < ROWS; boundary += 37) {
          byte[] bound = key(records, keys, boundary, keyBytes);
          // Every third row, so positions are gapped and the view is read at a nonzero base.
          int[] positions = new int[ROWS / 3 + 1];
          int count = 0;
          for (int row = 1; row < ROWS; row += 3) {
            positions[count++] = row;
          }
          int[] expected = new int[count];
          int kept = 0;
          for (int i = 0; i < count; i++) {
            if (Arrays.compareUnsigned(key(records, keys, positions[i], keyBytes), bound) <= 0) {
              expected[kept++] = positions[i];
            }
          }
          int actual = keys.keepFirstKeysAtMost(view, positions, count, records, boundary);
          assertArrayEquals(
              Arrays.copyOf(expected, kept),
              Arrays.copyOf(positions, actual),
              name + ", boundary row " + boundary);
        }
      } finally {
        state.close();
      }
    }
  }

  private static OrderKeys keys(
      ValueForm form, boolean floating, boolean unsigned, boolean descending) {
    return new OrderKeys(
        List.of(form, ValueForm.FIXED_8),
        List.of(descending, false),
        List.of(unsigned, false),
        List.of(floating, false),
        new int[] {0, 1});
  }

  private static byte[] key(MemorySegment records, OrderKeys keys, long record, int keyBytes) {
    return records
        .asSlice(record * keys.recordBytes() + keys.offset(0), keyBytes)
        .toArray(ValueLayout.JAVA_BYTE);
  }

  /** A small value pool, so rows tie, with each width's extremes; floating pools hold raw bits. */
  private static long[] pool(int width, boolean floating) {
    if (floating && width == 8) {
      return Arrays.stream(
              new double[] {
                -0.0,
                0.0,
                1.5,
                -1.5,
                -1e300,
                1e300,
                Double.NaN,
                Double.NEGATIVE_INFINITY,
                Double.POSITIVE_INFINITY,
                Double.MIN_VALUE,
                -Double.MIN_VALUE,
                42.0,
                // NaNs of the other sign and another payload, which order as the canonical NaN.
                Double.longBitsToDouble(0xfff8000000000000L),
                Double.longBitsToDouble(0x7ff0000000000001L)
              })
          .mapToLong(Double::doubleToRawLongBits)
          .toArray();
    }
    if (floating) {
      float[] floats = {
        -0.0f,
        0.0f,
        1.5f,
        -1.5f,
        -3e38f,
        3e38f,
        Float.NaN,
        Float.NEGATIVE_INFINITY,
        Float.POSITIVE_INFINITY,
        Float.MIN_VALUE,
        -Float.MIN_VALUE,
        42.0f
      };
      long[] bits = new long[floats.length + 1];
      for (int i = 0; i < floats.length; i++) {
        bits[i] = Float.floatToRawIntBits(floats[i]);
      }
      // A negative NaN, which orders as the canonical NaN.
      bits[floats.length] = Float.floatToRawIntBits(Float.NaN) | Integer.MIN_VALUE;
      return bits;
    }
    long top = width == 8 ? Long.MAX_VALUE : (1L << (8 * width - 1)) - 1;
    return new long[] {0, 1, -1, 2, -2, 100, -100, top, -top - 1, top / 3, -(top / 3)};
  }
}
