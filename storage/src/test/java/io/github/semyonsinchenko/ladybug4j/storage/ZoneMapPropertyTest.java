package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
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
  void skippedFloatingZonesHoldNoValueTheIeeeComparisonAccepts() {
    // A zone's bounds cover its non-NaN values (a zone of only NaN stores NaN bounds); its rows
    // may also hold NaN, which passes only <>, and both signed zeros.
    Random random = new Random(SEED);
    double[] specials = {
      0.0,
      -0.0,
      1.5,
      -1.5,
      Double.NaN,
      Double.POSITIVE_INFINITY,
      Double.NEGATIVE_INFINITY,
      Double.MIN_VALUE,
      -Double.MAX_VALUE
    };
    int skipped = 0;
    for (int zone = 0; zone < ZONES; zone++) {
      double[] values = new double[1 + random.nextInt(6)];
      double min = Double.NaN;
      double max = Double.NaN;
      for (int i = 0; i < values.length; i++) {
        values[i] =
            random.nextInt(3) == 0
                ? specials[random.nextInt(specials.length)]
                : random.nextInt(21) - 10 + (random.nextBoolean() ? 0.5 : 0.0);
        if (values[i] == values[i]) {
          min = min != min ? values[i] : Math.min(min, values[i]);
          max = max != max ? values[i] : Math.max(max, values[i]);
        }
      }
      for (int operator : COMPARISONS) {
        double[] constants = {
          min, max, specials[random.nextInt(specials.length)], values[0], random.nextInt(21) - 10
        };
        for (double constant : constants) {
          ColumnPredicate predicate = ColumnPredicate.compareFloating(operator, constant);
          if (!predicate.checkFloatingZoneMap(min, max).skipScan()) {
            continue;
          }
          skipped++;
          for (double value : values) {
            assertFalse(
                ieee(operator, value, constant),
                "zone [" + min + ", " + max + "] skipped " + predicate + " but holds " + value);
          }
        }
      }
    }
    assertTrue(skipped > ZONES / 2, "the property was exercised by only " + skipped + " skips");
  }

  @Test
  void skippedWideZonesHoldNoMatchingValue() {
    Random random = new Random(SEED);
    int skipped = 0;
    for (int zone = 0; zone < ZONES; zone++) {
      java.math.BigInteger a = randomWide(random);
      java.math.BigInteger b = randomWide(random);
      java.math.BigInteger min = a.min(b);
      java.math.BigInteger max = a.max(b);
      for (int operator : COMPARISONS) {
        java.math.BigInteger[] constants = {
          min,
          max,
          randomWide(random),
          min.subtract(java.math.BigInteger.ONE),
          max.add(java.math.BigInteger.ONE)
        };
        for (java.math.BigInteger constant : constants) {
          if (constant.bitLength() > 127) {
            continue;
          }
          ColumnPredicate predicate =
              ColumnPredicate.compareWide(
                  operator, constant.longValue(), constant.shiftRight(64).longValue());
          if (!predicate
              .checkWideZoneMap(
                  min.longValue(),
                  min.shiftRight(64).longValue(),
                  max.longValue(),
                  max.shiftRight(64).longValue())
              .skipScan()) {
            continue;
          }
          skipped++;
          for (java.math.BigInteger value : new java.math.BigInteger[] {min, max}) {
            assertFalse(
                oracleOfOrder(operator, value.compareTo(constant)),
                "zone [" + min + ", " + max + "] skipped " + predicate + " but holds " + value);
          }
        }
      }
    }
    assertTrue(skipped > ZONES, "the property was exercised by only " + skipped + " skips");
  }

  /** Values on both sides of the 64-bit word boundary and near the 128-bit edges. */
  private static java.math.BigInteger randomWide(Random random) {
    java.math.BigInteger base =
        switch (random.nextInt(4)) {
          case 0 -> java.math.BigInteger.ONE.shiftLeft(64);
          case 1 -> java.math.BigInteger.ONE.shiftLeft(126);
          case 2 -> java.math.BigInteger.valueOf(Long.MAX_VALUE);
          default -> java.math.BigInteger.ZERO;
        };
    java.math.BigInteger value = base.add(java.math.BigInteger.valueOf(random.nextInt(41) - 20));
    return random.nextBoolean() ? value : value.negate();
  }

  private static boolean ieee(int operator, double value, double constant) {
    return switch (operator) {
      case ColumnPredicate.EQUALS -> value == constant;
      case ColumnPredicate.NOT_EQUALS -> value != constant;
      case ColumnPredicate.GREATER_THAN -> value > constant;
      case ColumnPredicate.GREATER_THAN_EQUALS -> value >= constant;
      case ColumnPredicate.LESS_THAN -> value < constant;
      case ColumnPredicate.LESS_THAN_EQUALS -> value <= constant;
      default -> throw new AssertionError("no oracle for " + operator);
    };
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
    return oracleOfOrder(operator, order);
  }

  /** The comparison's verdict for {@code order}, the sign of value against constant. */
  private static boolean oracleOfOrder(int operator, int order) {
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
