package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.planner.PredicateForms;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Seeded property of widening-cast hints: whenever the zone-map hint pushed for {@code
 * CAST(property) op constant} skips a zone {@code [min, max]} of the property's values, no value of
 * the zone satisfies the comparison of the cast value with the constant. Covers every widening the
 * mapper accepts - signed and unsigned integers of every width to wider ones, {@code INT64} to
 * {@code INT128}, and decimals to more fraction and integer digits, one- and two-word - each
 * operator, constants at and beyond the property type's bounds, and decimal constants that do not
 * cast back exactly.
 */
class CastZoneMapHintPropertyTest {

  private static final int[] OPERATORS = {
    ColumnPredicate.EQUALS,
    ColumnPredicate.NOT_EQUALS,
    ColumnPredicate.GREATER_THAN,
    ColumnPredicate.GREATER_THAN_EQUALS,
    ColumnPredicate.LESS_THAN,
    ColumnPredicate.LESS_THAN_EQUALS
  };

  private record Widening(LogicalType property, LogicalType target) {}

  private static final List<Widening> WIDENINGS =
      List.of(
          integer(LogicalTypeId.INT8, LogicalTypeId.INT16),
          integer(LogicalTypeId.INT8, LogicalTypeId.INT64),
          integer(LogicalTypeId.INT16, LogicalTypeId.INT32),
          integer(LogicalTypeId.INT32, LogicalTypeId.INT64),
          integer(LogicalTypeId.INT64, LogicalTypeId.INT128),
          integer(LogicalTypeId.UINT8, LogicalTypeId.INT16),
          integer(LogicalTypeId.UINT8, LogicalTypeId.UINT64),
          integer(LogicalTypeId.UINT16, LogicalTypeId.INT32),
          integer(LogicalTypeId.UINT32, LogicalTypeId.INT64),
          integer(LogicalTypeId.UINT32, LogicalTypeId.UINT64),
          new Widening(LogicalType.decimal(4, 1), LogicalType.decimal(5, 2)),
          new Widening(LogicalType.decimal(18, 2), LogicalType.decimal(21, 2)),
          new Widening(LogicalType.decimal(18, 2), LogicalType.decimal(20, 4)),
          new Widening(LogicalType.decimal(9, 0), LogicalType.decimal(12, 3)),
          new Widening(LogicalType.decimal(30, 2), LogicalType.decimal(33, 5)));

  private static Widening integer(LogicalTypeId property, LogicalTypeId target) {
    return new Widening(LogicalType.of(property), LogicalType.of(target));
  }

  @Test
  void everyTestedCastIsAWidening() {
    for (Widening widening : WIDENINGS) {
      assertTrue(
          PredicateForms.widens(widening.property(), widening.target()), widening.toString());
    }
    assertFalse(
        PredicateForms.widens(
            LogicalType.of(LogicalTypeId.INT32), LogicalType.of(LogicalTypeId.INT32)));
    assertFalse(
        PredicateForms.widens(
            LogicalType.of(LogicalTypeId.INT32), LogicalType.of(LogicalTypeId.UINT64)));
    assertFalse(
        PredicateForms.widens(
            LogicalType.of(LogicalTypeId.UINT64), LogicalType.of(LogicalTypeId.INT128)));
    assertFalse(
        PredicateForms.widens(
            LogicalType.of(LogicalTypeId.UINT32), LogicalType.of(LogicalTypeId.INT32)));
    assertFalse(
        PredicateForms.widens(
            LogicalType.of(LogicalTypeId.INT32), LogicalType.of(LogicalTypeId.DOUBLE)));
    assertFalse(PredicateForms.widens(LogicalType.decimal(18, 2), LogicalType.decimal(18, 3)));
    assertFalse(PredicateForms.widens(LogicalType.decimal(18, 3), LogicalType.decimal(20, 2)));
  }

  @Test
  void skippedZonesHoldNoValueSatisfyingTheCastComparison() {
    Random random = new Random(88);
    int pushed = 0;
    int skipped = 0;
    for (Widening widening : WIDENINGS) {
      BigInteger[] range = range(widening.property());
      BigInteger factor = factor(widening);
      for (BigInteger constant : constants(widening, range, factor, random)) {
        for (int operator : OPERATORS) {
          Optional<ColumnPredicate> hint =
              ColumnPredicateConversion.castColumnPredicate(
                  operator, widening.property(), value(widening.target(), constant));
          if (hint.isEmpty()) {
            continue;
          }
          pushed++;
          for (BigInteger[] zone : zones(range, constant, factor, random)) {
            if (!skips(hint.get(), widening.property(), zone[0], zone[1])) {
              continue;
            }
            skipped++;
            for (BigInteger v : samples(zone, constant, factor, random)) {
              assertFalse(
                  holds(operator, v.multiply(factor), constant),
                  widening
                      + " CAST(x) op"
                      + operator
                      + " "
                      + constant
                      + " skipped zone ["
                      + zone[0]
                      + ", "
                      + zone[1]
                      + "] holding "
                      + v
                      + " with hint "
                      + hint.get());
            }
          }
        }
      }
    }
    assertTrue(pushed > 500, "only " + pushed + " hints pushed");
    assertTrue(skipped > 2_000, "only " + skipped + " zones skipped");
  }

  /** The inclusive bounds of the property's stored (unscaled) values. */
  private static BigInteger[] range(LogicalType type) {
    if (type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo decimal) {
      BigInteger limit = BigInteger.TEN.pow(decimal.precision()).subtract(BigInteger.ONE);
      return new BigInteger[] {limit.negate(), limit};
    }
    int bits = type.physicalType().width() * 8;
    boolean unsigned = type.id().name().startsWith("UINT");
    return unsigned
        ? new BigInteger[] {
          BigInteger.ZERO, BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)
        }
        : new BigInteger[] {
          BigInteger.ONE.shiftLeft(bits - 1).negate(),
          BigInteger.ONE.shiftLeft(bits - 1).subtract(BigInteger.ONE)
        };
  }

  /** The multiplier from a property value to the cast value's unscaled integer. */
  private static BigInteger factor(Widening widening) {
    if (widening.property().extraTypeInfo() instanceof LogicalType.DecimalTypeInfo source
        && widening.target().extraTypeInfo() instanceof LogicalType.DecimalTypeInfo target) {
      return BigInteger.TEN.pow(target.scale() - source.scale());
    }
    return BigInteger.ONE;
  }

  private static List<BigInteger> constants(
      Widening widening, BigInteger[] range, BigInteger factor, Random random) {
    BigInteger[] targetRange = range(widening.target());
    List<BigInteger> constants = new ArrayList<>();
    for (BigInteger bound : range) {
      BigInteger scaled = bound.multiply(factor);
      for (int delta = -2; delta <= 2; delta++) {
        constants.add(scaled.add(BigInteger.valueOf(delta)));
      }
    }
    for (long small = -3; small <= 3; small++) {
      constants.add(BigInteger.valueOf(small));
      constants.add(BigInteger.valueOf(small).multiply(factor));
    }
    constants.add(targetRange[0]);
    constants.add(targetRange[1]);
    for (int i = 0; i < 12; i++) {
      BigInteger inRange = uniform(range[0], range[1], random).multiply(factor);
      constants.add(inRange.add(BigInteger.valueOf(random.nextInt(9) - 4)));
    }
    List<BigInteger> fitting = new ArrayList<>();
    for (BigInteger constant : constants) {
      if (constant.compareTo(targetRange[0]) >= 0 && constant.compareTo(targetRange[1]) <= 0) {
        fitting.add(constant);
      }
    }
    return fitting;
  }

  private static List<BigInteger[]> zones(
      BigInteger[] range, BigInteger constant, BigInteger factor, Random random) {
    List<BigInteger[]> zones = new ArrayList<>();
    BigInteger near = clamp(divideFloor(constant, factor), range);
    for (int i = 0; i < 40; i++) {
      BigInteger a;
      BigInteger b;
      if (i % 2 == 0) {
        a = clamp(near.add(BigInteger.valueOf(random.nextInt(7) - 3)), range);
        b = clamp(near.add(BigInteger.valueOf(random.nextInt(7) - 3)), range);
      } else {
        a = uniform(range[0], range[1], random);
        b = i % 3 == 0 ? near : uniform(range[0], range[1], random);
      }
      zones.add(new BigInteger[] {a.min(b), a.max(b)});
    }
    zones.add(new BigInteger[] {range[0], range[0]});
    zones.add(new BigInteger[] {range[1], range[1]});
    zones.add(new BigInteger[] {range[0], range[1]});
    zones.add(new BigInteger[] {near, near});
    return zones;
  }

  private static List<BigInteger> samples(
      BigInteger[] zone, BigInteger constant, BigInteger factor, Random random) {
    List<BigInteger> samples = new ArrayList<>(List.of(zone[0], zone[1]));
    BigInteger near = divideFloor(constant, factor);
    for (int delta = -2; delta <= 2; delta++) {
      BigInteger v = near.add(BigInteger.valueOf(delta));
      if (v.compareTo(zone[0]) >= 0 && v.compareTo(zone[1]) <= 0) {
        samples.add(v);
      }
    }
    for (int i = 0; i < 6; i++) {
      samples.add(uniform(zone[0], zone[1], random));
    }
    return samples;
  }

  private static boolean skips(
      ColumnPredicate hint, LogicalType property, BigInteger min, BigInteger max) {
    if (property.physicalType() == PhysicalTypeId.INT128) {
      return hint.checkWideZoneMap(
              min.longValue(),
              min.shiftRight(64).longValue(),
              max.longValue(),
              max.shiftRight(64).longValue())
          .skipScan();
    }
    return hint.checkZoneMap(min.longValueExact(), max.longValueExact()).skipScan();
  }

  private static boolean holds(int operator, BigInteger value, BigInteger constant) {
    int order = value.compareTo(constant);
    return switch (operator) {
      case ColumnPredicate.EQUALS -> order == 0;
      case ColumnPredicate.NOT_EQUALS -> order != 0;
      case ColumnPredicate.GREATER_THAN -> order > 0;
      case ColumnPredicate.GREATER_THAN_EQUALS -> order >= 0;
      case ColumnPredicate.LESS_THAN -> order < 0;
      case ColumnPredicate.LESS_THAN_EQUALS -> order <= 0;
      default -> throw new IllegalArgumentException("operator " + operator);
    };
  }

  /** The constant as the binder's folded value of the cast's type. */
  private static BoundValue value(LogicalType target, BigInteger constant) {
    if (target.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo) {
      return new BoundValue.DecimalValue(
          constant.longValue(), constant.shiftRight(64).longValue(), target);
    }
    if (target.id() == LogicalTypeId.INT128) {
      return new BoundValue.Int128Value(constant.longValue(), constant.shiftRight(64).longValue());
    }
    return new BoundValue.IntegerValue(target.id(), constant.longValue());
  }

  private static BigInteger divideFloor(BigInteger value, BigInteger divisor) {
    return value.subtract(value.mod(divisor)).divide(divisor);
  }

  private static BigInteger clamp(BigInteger value, BigInteger[] range) {
    return value.max(range[0]).min(range[1]);
  }

  private static BigInteger uniform(BigInteger low, BigInteger high, Random random) {
    BigInteger span = high.subtract(low).add(BigInteger.ONE);
    BigInteger pick = new BigInteger(span.bitLength() + 8, random).mod(span);
    return low.add(pick);
  }
}
