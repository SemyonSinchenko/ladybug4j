package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Seeded property: whenever a zone-map check returns {@code SKIP_SCAN} for a zone {@code [min,
 * max]}, an independent oracle rejects every value of the zone, so skipping never drops a row.
 */
class ZoneMapPropertyTest {

  private static final long SEED = 25_1L;
  private static final int ZONES = 2_000;
  private static final int INTERIOR_SAMPLES = 16;

  private static final int[] COMPARISONS = {
    ColumnPredicate.EQUALS,
    ColumnPredicate.NOT_EQUALS,
    ColumnPredicate.GREATER_THAN,
    ColumnPredicate.GREATER_THAN_EQUALS,
    ColumnPredicate.LESS_THAN,
    ColumnPredicate.LESS_THAN_EQUALS
  };

  private static final long[] EDGES = {
    Long.MIN_VALUE, Long.MIN_VALUE + 1, -1, 0, 1, Long.MAX_VALUE
  };

  @Test
  void skippedInt64ZonesHoldNoMatchingValue() {
    Random random = new Random(SEED);
    int skipped = 0;
    for (int zone = 0; zone < ZONES; zone++) {
      long a = randomValue(random);
      long b = randomValue(random);
      long min = Math.min(a, b);
      long max = Math.max(a, b);
      long[] values = zoneValues(random, min, max);
      for (int operator : COMPARISONS) {
        long[] constants = {
          min, max, randomValue(random), min - 1, max + 1, values[values.length - 1]
        };
        for (long constant : constants) {
          ColumnPredicate predicate = ColumnPredicate.compare(operator, constant);
          if (!predicate.checkZoneMap(min, max).skipScan()) {
            continue;
          }
          skipped++;
          for (long value : values) {
            assertFalse(
                oracle(operator, value, constant),
                "zone [" + min + ", " + max + "] skipped " + predicate + " but holds " + value);
          }
          if (min <= constant && constant <= max) {
            assertFalse(oracle(operator, constant, constant), "skipped zone holds " + constant);
          }
        }
      }
      // A conjunction skips when any member skips; its oracle is the conjunction of the members.
      ColumnPredicate first = ColumnPredicate.compare(pick(random), randomValue(random));
      ColumnPredicate second = ColumnPredicate.compare(pick(random), randomValue(random));
      if (ColumnPredicateSet.of(List.of(first, second)).checkZoneMap(min, max).skipScan()) {
        for (long value : values) {
          assertFalse(
              oracle(first.expressionType(), value, first.constant())
                  && oracle(second.expressionType(), value, second.constant()),
              "zone [" + min + ", " + max + "] skipped " + first + " AND " + second);
        }
      }
    }
    assertTrue(skipped > ZONES, "the property was exercised by only " + skipped + " skips");
  }

  @Test
  void skippedStringZonesHoldNoMatchingValue() {
    // String columns contribute no value bounds to the zone check (Column.mergedBound and
    // Segment.statisticBound return null), exactly like native zone maps of string columns; the
    // check is therefore made with absent bounds, as the scan makes it.
    Random random = new Random(SEED);
    for (int zone = 0; zone < ZONES; zone++) {
      byte[] a = randomString(random);
      byte[] b = randomString(random);
      byte[] min = Arrays.compareUnsigned(a, b) <= 0 ? a : b;
      byte[] max = min == a ? b : a;
      byte[] constant = random.nextBoolean() ? randomString(random) : min;
      ColumnPredicateSet predicates =
          ColumnPredicateSet.of(List.of(ColumnPredicate.stringEquals(constant)));
      if (!predicates.checkZoneMap(null, null).skipScan()) {
        continue;
      }
      assertFalse(Arrays.equals(min, constant), "skipped zone holds its minimum");
      assertFalse(Arrays.equals(max, constant), "skipped zone holds its maximum");
      assertFalse(
          Arrays.compareUnsigned(min, constant) <= 0 && Arrays.compareUnsigned(constant, max) <= 0,
          "skipped zone holds the constant");
    }
  }

  private static boolean oracle(int operator, long value, long constant) {
    int order = Long.compare(value, constant);
    return switch (operator) {
      case ColumnPredicate.EQUALS -> order == 0;
      case ColumnPredicate.NOT_EQUALS -> order != 0;
      case ColumnPredicate.GREATER_THAN -> order > 0;
      case ColumnPredicate.GREATER_THAN_EQUALS -> order >= 0;
      case ColumnPredicate.LESS_THAN -> order < 0;
      case ColumnPredicate.LESS_THAN_EQUALS -> order <= 0;
      default -> throw new AssertionError("no oracle for " + operator);
    };
  }

  private static int pick(Random random) {
    return COMPARISONS[random.nextInt(COMPARISONS.length)];
  }

  /** Small values collide often (constant zones, equal bounds); edges cover overflow. */
  private static long randomValue(Random random) {
    return switch (random.nextInt(4)) {
      case 0 -> EDGES[random.nextInt(EDGES.length)];
      case 1 -> random.nextLong();
      default -> random.nextInt(41) - 20;
    };
  }

  /** {@code min}, {@code max}, and sampled interior values of the zone. */
  private static long[] zoneValues(Random random, long min, long max) {
    long[] values = new long[2 + INTERIOR_SAMPLES];
    values[0] = min;
    values[1] = max;
    long span = max - min;
    boolean spanFits = span >= 0 && span < Long.MAX_VALUE;
    for (int i = 2; i < values.length; i++) {
      // A zone wider than Long.MAX_VALUE is sampled from the whole domain and clamped into it.
      values[i] =
          spanFits
              ? min + Math.floorMod(random.nextLong(), span + 1)
              : Math.clamp(random.nextLong(), min, max);
    }
    return values;
  }

  private static byte[] randomString(Random random) {
    String[] alphabet = {"", "a", "b", "é", "ab", "ba", "z", "日"};
    StringBuilder value = new StringBuilder();
    int length = random.nextInt(3);
    for (int i = 0; i < length; i++) {
      value.append(alphabet[random.nextInt(alphabet.length)]);
    }
    return value.toString().getBytes(StandardCharsets.UTF_8);
  }
}
