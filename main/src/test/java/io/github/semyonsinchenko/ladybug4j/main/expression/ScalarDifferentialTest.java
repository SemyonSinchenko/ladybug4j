package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.call;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.column;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.generated;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;
import org.opentest4j.AssertionFailedError;

/**
 * The vector evaluators and generated stages against the independent row oracle over seeded
 * batches: nulls, every selection form, flat and unflat inputs, tails, sliced windows, empty and
 * multibyte strings, dates, and invalid date strings. {@link Differential#SEEDS} seeds per shape.
 */
@Timeout(600)
class ScalarDifferentialTest {

  private static final List<String> COMPARISONS =
      List.of(
          "EQUALS",
          "NOT_EQUALS",
          "LESS_THAN",
          "LESS_THAN_EQUALS",
          "GREATER_THAN",
          "GREATER_THAN_EQUALS");

  private static final List<LogicalTypeId> TYPES =
      List.of(
          LogicalTypeId.INT64,
          LogicalTypeId.DATE,
          LogicalTypeId.STRING,
          LogicalTypeId.BOOL,
          LogicalTypeId.INTERNAL_ID);

  /** The integer widths of change 121 beside INT64, SERIAL included. */
  private static final List<LogicalTypeId> INTEGER_WIDTHS =
      List.of(
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.SERIAL,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8);

  /** The floating types of change 122. */
  private static final List<LogicalTypeId> FLOATING =
      List.of(LogicalTypeId.DOUBLE, LogicalTypeId.FLOAT);

  /** The 128-bit types of change 123. */
  private static final List<LogicalTypeId> WIDE =
      List.of(LogicalTypeId.INT128, LogicalTypeId.UINT128);

  /** A decimal of each physical width (change 123). */
  private static final List<LogicalType> DECIMALS =
      List.of(
          LogicalType.decimal(4, 2),
          LogicalType.decimal(9, 3),
          LogicalType.decimal(18, 4),
          LogicalType.decimal(38, 10));

  /** {@code DATE} and the timestamp types of change 124. */
  private static final List<LogicalTypeId> TEMPORAL =
      List.of(
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ);

  /** Native's common type of each mixed temporal pair the expression fixture compares. */
  private static final List<LogicalTypeId[]> MIXED_TEMPORAL =
      List.of(
          new LogicalTypeId[] {
            LogicalTypeId.DATE, LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP
          },
          new LogicalTypeId[] {
            LogicalTypeId.DATE, LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP_NS
          },
          new LogicalTypeId[] {
            LogicalTypeId.DATE, LogicalTypeId.TIMESTAMP_SEC, LogicalTypeId.TIMESTAMP_SEC
          },
          new LogicalTypeId[] {
            LogicalTypeId.DATE, LogicalTypeId.TIMESTAMP_TZ, LogicalTypeId.TIMESTAMP_TZ
          },
          new LogicalTypeId[] {
            LogicalTypeId.TIMESTAMP_MS, LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP_NS
          },
          new LogicalTypeId[] {
            LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP
          },
          new LogicalTypeId[] {
            LogicalTypeId.TIMESTAMP_SEC, LogicalTypeId.TIMESTAMP_MS, LogicalTypeId.TIMESTAMP_MS
          },
          new LogicalTypeId[] {
            LogicalTypeId.TIMESTAMP_TZ, LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP
          },
          new LogicalTypeId[] {
            LogicalTypeId.TIMESTAMP_TZ, LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP_NS
          });

  private record Shape(
      String name,
      BoundExpression expression,
      List<PropertyExpression> unflat,
      List<PropertyExpression> flat,
      boolean invalidDates) {}

  @TestFactory
  Stream<DynamicTest> everyShapeAgreesWithTheRowOracle() {
    return shapes().stream()
        .map(
            shape ->
                DynamicTest.dynamicTest(
                    shape.name(),
                    () -> {
                      Differential.Stats stats =
                          Differential.check(
                              shape.expression(),
                              shape.unflat().stream().map(Shapes::generated).toList(),
                              shape.flat().stream().map(Shapes::generated).toList(),
                              shape.invalidDates(),
                              Differential.SEEDS,
                              UnaryOperator.identity());
                      assertTrue(stats.rows() > 0, shape.name() + " compared no rows");
                      if (shape.invalidDates()) {
                        assertTrue(stats.failedSeeds() > 0, shape.name() + " never failed");
                        assertTrue(
                            stats.failedSeeds() < Differential.SEEDS,
                            shape.name() + " always failed");
                      }
                    }));
  }

  @Test
  void theShapeListCoversEveryTypeOperatorAndInputForm() {
    // Per type: six comparisons in four input forms, and IS_NOT_NULL; then sixteen mixed shapes,
    // change 119's twenty-two and two empty-needle shapes of 135.17 (D4); then per integer width of
    // change 121 six comparisons in two
    // input forms, five arithmetic operators, negation, and a narrowing and a widening cast; then
    // per floating type of change 122 the same comparisons and two against a NaN constant
    // (135.17), arithmetic and negation, casts to
    // INT8, UINT64, DOUBLE and FLOAT, and ^ over DOUBLE; then per 128-bit type of change 123 the
    // same comparisons, arithmetic and negation and three casts, and per decimal width two
    // comparisons in two input forms, +, -, %, negation, four casts from it and one to it, and *
    // where the product's precision fits; then per timestamp type of change 124 six comparisons
    // in two input forms and one against a constant, every temporal cast, and two comparisons
    // per mixed pair; last per mismatched exact pair of change 135.17 (D5) six comparisons unflat
    // and two flat.
    assertEquals(
        TYPES.size() * (COMPARISONS.size() * 4 + 1)
            + 16
            + 22
            + 2
            + INTEGER_WIDTHS.size() * (COMPARISONS.size() * 2 + 5 + 1 + 2)
            + FLOATING.size() * (COMPARISONS.size() * 4 + 5 + 1 + 4)
            + 1
            + WIDE.size() * (COMPARISONS.size() * 2 + 5 + 1 + 3)
            + DECIMALS.size() * (2 * 2 + 2 + 1 + 1 + 5)
            + 3
            + (TEMPORAL.size() - 1) * (COMPARISONS.size() * 2 + 1)
            + TEMPORAL.size() * (TEMPORAL.size() - 1)
            + MIXED_TEMPORAL.size() * 2
            + MIXED_EXACT.size() * (COMPARISONS.size() + 2)
            + DIVERGENCE_SHAPES,
        shapes().size());
  }

  /**
   * Change 135.17 (D5): the mismatched exact pairs whose native common type is {@code DOUBLE}, as
   * the binder binds them (a narrower integer cast to {@code INT128}, a narrower decimal to
   * precision 38): the left type, the right type, and the types they are compared as.
   */
  private static final List<LogicalType[]> MIXED_EXACT =
      List.of(
          new LogicalType[] {wide(LogicalTypeId.INT128), wide(LogicalTypeId.UINT128)},
          new LogicalType[] {wide(LogicalTypeId.UINT128), wide(LogicalTypeId.INT128)},
          new LogicalType[] {wide(LogicalTypeId.INT64), wide(LogicalTypeId.UINT128)},
          new LogicalType[] {wide(LogicalTypeId.UINT128), wide(LogicalTypeId.INT8)},
          new LogicalType[] {LogicalType.decimal(38, 10), wide(LogicalTypeId.INT128)},
          new LogicalType[] {wide(LogicalTypeId.INT128), LogicalType.decimal(38, 10)},
          new LogicalType[] {LogicalType.decimal(38, 10), wide(LogicalTypeId.INT64)},
          new LogicalType[] {LogicalType.decimal(18, 4), wide(LogicalTypeId.UINT128)},
          new LogicalType[] {wide(LogicalTypeId.UINT128), LogicalType.decimal(38, 10)},
          new LogicalType[] {LogicalType.decimal(38, 0), LogicalType.decimal(38, 10)},
          new LogicalType[] {LogicalType.decimal(4, 2), LogicalType.decimal(38, 0)});

  private static LogicalType wide(LogicalTypeId type) {
    return LogicalType.of(type);
  }

  /** The type the binder compares an operand of {@code type} as (change 135.17, D5). */
  private static LogicalType exactComparisonType(LogicalType type) {
    if (type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo decimal) {
      return type.physicalType()
              == io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId.INT128
          ? type
          : LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, decimal.scale());
    }
    return type.id() == LogicalTypeId.UINT128 || type.id() == LogicalTypeId.INT128
        ? type
        : LogicalType.of(LogicalTypeId.INT128);
  }

  /**
   * Change 135.17 (D5): per mismatched exact pair the six comparisons over two unflat columns, and
   * {@code =} and {@code <} with the left operand flat, in the bound form the binder gives them.
   * The values include the 128-bit limits, one unit around 2^53, 2^63 and 2^64, negative values
   * against unsigned ones, and whole numbers of every decimal unit, so equal values at different
   * scales occur.
   */
  private static List<Shape> mixedExactShapes() {
    List<Shape> shapes = new ArrayList<>();
    for (LogicalType[] pair : MIXED_EXACT) {
      PropertyExpression a = column("u", "l", pair[0]);
      PropertyExpression b = column("u", "r", pair[1]);
      PropertyExpression f = column("f", "l", pair[0]);
      BoundExpression left = Shapes.cast(a, exactComparisonType(pair[0]));
      BoundExpression right = Shapes.cast(b, exactComparisonType(pair[1]));
      BoundExpression flatLeft = Shapes.cast(f, exactComparisonType(pair[0]));
      String name = pair[0] + " " + pair[1];
      for (String comparison : COMPARISONS) {
        shapes.add(
            new Shape(
                comparison + " " + name + " unflat-unflat",
                call(comparison, left, right),
                List.of(a, b),
                List.of(),
                false));
      }
      for (String comparison : List.of("EQUALS", "LESS_THAN")) {
        shapes.add(
            new Shape(
                comparison + " " + name + " flat-unflat",
                call(comparison, flatLeft, right),
                List.of(b),
                List.of(f),
                false));
      }
    }
    return shapes;
  }

  /**
   * Change 124 ("Timestamp tier differential"): per timestamp type the comparisons unflat and flat
   * and one against a constant, every cast between two of {@code DATE} and the timestamp types, and
   * each mixed pair of the fixture compared at native's common type. The values include the {@code
   * INT64} limits, the edges where a multiplication overflows, and values before the epoch with
   * remainders below every unit, so truncation, floor and overflow errors and their row order are
   * compared too.
   */
  private static List<Shape> temporalShapes() {
    List<Shape> shapes = new ArrayList<>();
    for (LogicalTypeId type : TEMPORAL.subList(1, TEMPORAL.size())) {
      PropertyExpression a = column("u", "a", type);
      PropertyExpression b = column("u", "b", type);
      PropertyExpression f = column("f", "a", type);
      for (String comparison : COMPARISONS) {
        shapes.add(
            new Shape(
                comparison + " " + type + " unflat-unflat",
                call(comparison, a, b),
                List.of(a, b),
                List.of(),
                false));
        shapes.add(
            new Shape(
                comparison + " " + type + " flat-unflat",
                call(comparison, f, a),
                List.of(a),
                List.of(f),
                false));
      }
      shapes.add(
          new Shape(
              "GREATER_THAN " + type + " constant",
              call("GREATER_THAN", a, Shapes.timestamp(type, -1L)),
              List.of(a),
              List.of(),
              false));
    }
    for (LogicalTypeId source : TEMPORAL) {
      PropertyExpression a = column("u", "a", source);
      for (LogicalTypeId target : TEMPORAL) {
        if (source != target) {
          shapes.add(
              new Shape(
                  "CAST " + source + " AS " + target,
                  Shapes.cast(a, LogicalType.of(target)),
                  List.of(a),
                  List.of(),
                  false));
        }
      }
    }
    for (LogicalTypeId[] pair : MIXED_TEMPORAL) {
      PropertyExpression l = column("u", "l", pair[0]);
      PropertyExpression r = column("u", "r", pair[1]);
      PropertyExpression fr = column("f", "r", pair[1]);
      LogicalType common = LogicalType.of(pair[2]);
      shapes.add(
          new Shape(
              "LESS_THAN " + pair[0] + " " + pair[1],
              call("LESS_THAN", Shapes.cast(l, common), Shapes.cast(r, common)),
              List.of(l, r),
              List.of(),
              false));
      shapes.add(
          new Shape(
              "EQUALS " + pair[0] + " " + pair[1] + " flat",
              call("EQUALS", Shapes.cast(l, common), Shapes.cast(fr, common)),
              List.of(l),
              List.of(fr),
              false));
    }
    return shapes;
  }

  /**
   * Change 121: per integer width, the comparisons unflat and flat, the checked arithmetic, the
   * negation, and casts to a narrower and a wider type; the values reach each width's extremes, so
   * overflow errors and their row order are compared too.
   */
  private static List<Shape> integerWidthShapes() {
    List<Shape> shapes = new ArrayList<>();
    for (LogicalTypeId type : INTEGER_WIDTHS) {
      PropertyExpression a = column("u", "a", type);
      PropertyExpression b = column("u", "b", type);
      PropertyExpression f = column("f", "a", type);
      for (String comparison : COMPARISONS) {
        shapes.add(
            new Shape(
                comparison + " " + type + " unflat-unflat",
                call(comparison, a, b),
                List.of(a, b),
                List.of(),
                false));
        shapes.add(
            new Shape(
                comparison + " " + type + " flat-unflat",
                call(comparison, f, a),
                List.of(a),
                List.of(f),
                false));
      }
      for (String operator : List.of("+", "-", "*", "/", "%")) {
        shapes.add(
            new Shape(
                operator + " " + type, call(operator, a, b), List.of(a, b), List.of(), false));
      }
      shapes.add(new Shape("NEGATE " + type, call("NEGATE", a), List.of(a), List.of(), false));
      String narrower = type.name().startsWith("UINT") ? "TO_INT8" : "TO_UINT8";
      shapes.add(new Shape(narrower + " " + type, call(narrower, a), List.of(a), List.of(), false));
      shapes.add(new Shape("TO_INT64 " + type, call("TO_INT64", a), List.of(a), List.of(), false));
    }
    return shapes;
  }

  /**
   * Change 122: per floating type, the comparisons unflat and flat and (change 135.17, D1) against
   * a NaN constant on either side, the unchecked arithmetic, the negation, casts to a narrow and a
   * wide integer type and to both floating types, and {@code ^}; the values include NaN of both
   * signs, signed zeros, infinities and halves, so NaN rules and cast failures and their row order
   * are compared too.
   */
  private static List<Shape> floatingShapes() {
    List<Shape> shapes = new ArrayList<>();
    for (LogicalTypeId type : FLOATING) {
      PropertyExpression a = column("u", "a", type);
      PropertyExpression b = column("u", "b", type);
      PropertyExpression f = column("f", "a", type);
      for (String comparison : COMPARISONS) {
        shapes.add(
            new Shape(
                comparison + " " + type + " unflat-unflat",
                call(comparison, a, b),
                List.of(a, b),
                List.of(),
                false));
        shapes.add(
            new Shape(
                comparison + " " + type + " flat-unflat",
                call(comparison, f, a),
                List.of(a),
                List.of(f),
                false));
        // Change 135.17 (D1): a NaN constant on either side, IEEE in every tier.
        shapes.add(
            new Shape(
                comparison + " " + type + " unflat-NaN",
                call(comparison, a, Shapes.floating(type, Double.NaN)),
                List.of(a),
                List.of(),
                false));
        shapes.add(
            new Shape(
                comparison + " " + type + " NaN-unflat",
                call(comparison, Shapes.floating(type, Double.NaN), a),
                List.of(a),
                List.of(),
                false));
      }
      for (String operator : List.of("+", "-", "*", "/", "%")) {
        shapes.add(
            new Shape(
                operator + " " + type, call(operator, a, b), List.of(a, b), List.of(), false));
      }
      shapes.add(new Shape("NEGATE " + type, call("NEGATE", a), List.of(a), List.of(), false));
      for (String cast : List.of("TO_INT8", "TO_UINT64", "TO_DOUBLE", "TO_FLOAT")) {
        shapes.add(new Shape(cast + " " + type, call(cast, a), List.of(a), List.of(), false));
      }
    }
    PropertyExpression x = column("u", "a", LogicalTypeId.DOUBLE);
    PropertyExpression y = column("u", "b", LogicalTypeId.DOUBLE);
    shapes.add(new Shape("^ DOUBLE", call("^", x, y), List.of(x, y), List.of(), false));
    return shapes;
  }

  /**
   * Change 123: per 128-bit type the comparisons unflat and flat, the checked arithmetic, the
   * negation and casts to INT64, DOUBLE and the other 128-bit type; per decimal width comparisons,
   * the arithmetic over the binder's result types and operand casts, negation, rescaling casts with
   * ties, casts to INT64, DOUBLE and UINT128, and a cast from INT64. The values reach each type's
   * extremes and the carries between the 64-bit words, so overflow errors and their row order are
   * compared too.
   */
  private static List<Shape> exactShapes() {
    List<Shape> shapes = new ArrayList<>();
    for (LogicalTypeId type : WIDE) {
      PropertyExpression a = column("u", "a", type);
      PropertyExpression b = column("u", "b", type);
      PropertyExpression f = column("f", "a", type);
      for (String comparison : COMPARISONS) {
        shapes.add(
            new Shape(
                comparison + " " + type + " unflat-unflat",
                call(comparison, a, b),
                List.of(a, b),
                List.of(),
                false));
        shapes.add(
            new Shape(
                comparison + " " + type + " flat-unflat",
                call(comparison, f, a),
                List.of(a),
                List.of(f),
                false));
      }
      for (String operator : List.of("+", "-", "*", "/", "%")) {
        shapes.add(
            new Shape(
                operator + " " + type, call(operator, a, b), List.of(a, b), List.of(), false));
      }
      shapes.add(new Shape("NEGATE " + type, call("NEGATE", a), List.of(a), List.of(), false));
      String other = type == LogicalTypeId.INT128 ? "TO_UINT128" : "TO_INT128";
      for (String cast : List.of("TO_INT64", "TO_DOUBLE", other)) {
        shapes.add(new Shape(cast + " " + type, call(cast, a), List.of(a), List.of(), false));
      }
    }
    for (LogicalType type : DECIMALS) {
      LogicalType.DecimalTypeInfo info = (LogicalType.DecimalTypeInfo) type.extraTypeInfo();
      int p = info.precision();
      int s = info.scale();
      PropertyExpression a = column("u", "a", type);
      PropertyExpression b = column("u", "b", type);
      PropertyExpression f = column("f", "a", type);
      for (String comparison : List.of("LESS_THAN", "EQUALS")) {
        shapes.add(
            new Shape(
                comparison + " " + type + " unflat-unflat",
                call(comparison, a, b),
                List.of(a, b),
                List.of(),
                false));
        shapes.add(
            new Shape(
                comparison + " " + type + " flat-unflat",
                call(comparison, f, a),
                List.of(a),
                List.of(f),
                false));
      }
      // Native resultingParams of + and - over two equal types: one more digit and one more
      // decimal place below precision 38, the operands' type at 38.
      LogicalType sum = p < 38 ? LogicalType.decimal(p + 1, s + 1) : type;
      for (String operator : List.of("+", "-")) {
        shapes.add(
            new Shape(
                operator + " " + type,
                call(operator, sum, Shapes.cast(a, sum), Shapes.cast(b, sum)),
                List.of(a, b),
                List.of(),
                false));
      }
      if (2 * p + 1 <= 38) {
        shapes.add(
            new Shape(
                "* " + type,
                call("*", LogicalType.decimal(2 * p + 1, 2 * s), a, b),
                List.of(a, b),
                List.of(),
                false));
      }
      shapes.add(new Shape("% " + type, call("%", type, a, b), List.of(a, b), List.of(), false));
      shapes.add(
          new Shape("NEGATE " + type, call("NEGATE", type, a), List.of(a), List.of(), false));
      for (LogicalType target :
          List.of(
              LogicalType.INT64,
              LogicalType.of(LogicalTypeId.DOUBLE),
              LogicalType.of(LogicalTypeId.UINT128),
              LogicalType.decimal(p, s - 1))) {
        shapes.add(
            new Shape(
                "CAST " + type + " AS " + target,
                Shapes.cast(a, target),
                List.of(a),
                List.of(),
                false));
      }
      PropertyExpression x = column("u", "x", LogicalTypeId.INT64);
      shapes.add(
          new Shape("CAST INT64 AS " + type, Shapes.cast(x, type), List.of(x), List.of(), false));
    }
    return shapes;
  }

  /** The unsigned types whose negation change 135.17 (D10) checks. */
  private static final List<LogicalTypeId> UNSIGNED =
      List.of(
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8,
          LogicalTypeId.UINT128);

  /** Ten unsigned negation shapes, four floating casts and eleven decimal arithmetic shapes. */
  private static final int DIVERGENCE_SHAPES = UNSIGNED.size() * 2 + 4 + 11 + 6;

  /**
   * Change 135.17. D10: per unsigned type the checked negation beside a division by a zero
   * difference, in both operand orders, so the first error is the negation's or the division's by
   * the row reference evaluator's post order, whatever the rows. D11: floating casts to {@code
   * UINT8} and {@code UINT128} over values rounding up to 0 or past it (the INT128_MIN arithmetic
   * and the wide decimal casts to {@code UINT128} are the exact shapes above). D13: per decimal
   * width {@code +} with the added integer digit (precision 18 capped), {@code -} with an {@code
   * INT8} operand cast to the result type, and {@code *} with an {@code INT64} operand as {@code
   * DECIMAL(19, 0)} where the product fits precision 38.
   */
  private static List<Shape> divergenceShapes() {
    List<Shape> shapes = new ArrayList<>();
    for (LogicalTypeId type : UNSIGNED) {
      PropertyExpression a = column("u", "a", type);
      PropertyExpression b = column("u", "b", type);
      BoundExpression divide = call("/", a, call("-", b, b));
      shapes.add(
          new Shape(
              "NEGATE before / " + type,
              call("+", call("NEGATE", a), divide),
              List.of(a, b),
              List.of(),
              false));
      shapes.add(
          new Shape(
              "/ before NEGATE " + type,
              call("+", divide, call("NEGATE", a)),
              List.of(a, b),
              List.of(),
              false));
    }
    for (LogicalTypeId type : FLOATING) {
      PropertyExpression a = column("u", "a", type);
      for (String cast : List.of("TO_UINT8", "TO_UINT128")) {
        shapes.add(new Shape(cast + " " + type, call(cast, a), List.of(a), List.of(), false));
      }
    }
    PropertyExpression x = column("u", "x", LogicalTypeId.INT64);
    PropertyExpression y = column("u", "y", LogicalTypeId.INT8);
    for (LogicalType type : DECIMALS) {
      LogicalType.DecimalTypeInfo info = (LogicalType.DecimalTypeInfo) type.extraTypeInfo();
      int p = info.precision();
      int s = info.scale();
      int cap = p <= 18 ? 18 : 38;
      PropertyExpression a = column("u", "a", type);
      PropertyExpression b = column("u", "b", type);
      LogicalType sum = LogicalType.decimal(Math.min(cap, p + 1), s);
      shapes.add(
          new Shape(
              "+ D13 " + type,
              call("+", sum, Shapes.cast(a, sum), Shapes.cast(b, sum)),
              List.of(a, b),
              List.of(),
              false));
      LogicalType difference = LogicalType.decimal(Math.min(cap, Math.max(p - s, 3) + s + 1), s);
      shapes.add(
          new Shape(
              "- INT8 D13 " + type,
              call("-", difference, Shapes.cast(a, difference), Shapes.cast(y, difference)),
              List.of(a, y),
              List.of(),
              false));
      if (p <= 18) {
        // A product with an INT128 operand capped at precision 38 and checked (coordinator rule).
        PropertyExpression h = column("u", "h", LogicalTypeId.INT128);
        LogicalType capped = LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, s);
        BoundExpression wide = Shapes.cast(h, LogicalType.decimal(38, 0));
        shapes.add(
            new Shape(
                "* INT128 capped " + type,
                call("*", capped, a, wide),
                List.of(a, h),
                List.of(),
                false));
        shapes.add(
            new Shape(
                "INT128 * capped " + type,
                call("*", capped, wide, a),
                List.of(a, h),
                List.of(),
                false));
      }
      if (p + 19 + 1 <= LogicalType.MAX_DECIMAL_PRECISION) {
        LogicalType product = LogicalType.decimal(p + 19 + 1, s);
        shapes.add(
            new Shape(
                "* INT64 D13 " + type,
                call("*", product, a, Shapes.cast(x, LogicalType.decimal(19, 0))),
                List.of(a, x),
                List.of(),
                false));
      }
    }
    return shapes;
  }

  @Test
  void aDeliberatelyFlippedOperatorFailsTheDifferential() {
    PropertyExpression a = column("u", "a", LogicalTypeId.INT64);
    PropertyExpression b = column("u", "b", LogicalTypeId.INT64);
    FunctionOverload notEquals =
        FunctionRegistry.builtIn()
            .lookup("NOT_EQUALS")
            .orElseThrow()
            .matchScalar(List.of(LogicalTypeId.INT64, LogicalTypeId.INT64));
    UnaryOperator<ExpressionDescription> flip =
        description -> {
          ExpressionDescription.Function equals = (ExpressionDescription.Function) description;
          return new ExpressionDescription.Function(
              notEquals,
              KernelDescriptors.forOverload(notEquals).orElseThrow(),
              equals.children(),
              equals.type(),
              equals.source());
        };
    // Only a value mismatch counts: a harness error would also be an AssertionError.
    AssertionFailedError mismatch =
        assertThrows(
            AssertionFailedError.class,
            () ->
                Differential.check(
                    call("EQUALS", a, b),
                    List.of(generated(a), generated(b)),
                    List.of(),
                    false,
                    Differential.SEEDS,
                    flip));
    assertTrue(
        mismatch.getMessage().matches("(?s)seed \\d+ EQUALS\\(u\\.a,u\\.b\\) row \\d+ .*"),
        mismatch.getMessage());
    assertTrue(mismatch.isExpectedDefined() && mismatch.isActualDefined(), mismatch.getMessage());
    assertNotEquals(mismatch.getExpected().getValue(), mismatch.getActual().getValue());
  }

  private static List<Shape> shapes() {
    List<Shape> shapes = new ArrayList<>();
    shapes.addAll(integerWidthShapes());
    shapes.addAll(floatingShapes());
    shapes.addAll(exactShapes());
    shapes.addAll(temporalShapes());
    shapes.addAll(mixedExactShapes());
    shapes.addAll(divergenceShapes());
    for (LogicalTypeId type : TYPES) {
      PropertyExpression a = column("u", "a", type);
      PropertyExpression b = column("u", "b", type);
      PropertyExpression f = column("f", "a", type);
      PropertyExpression g = column("f", "b", type);
      for (String comparison : COMPARISONS) {
        shapes.add(
            new Shape(
                comparison + " " + type + " unflat-unflat",
                call(comparison, a, b),
                List.of(a, b),
                List.of(),
                false));
        shapes.add(
            new Shape(
                comparison + " " + type + " unflat-flat",
                call(comparison, a, f),
                List.of(a),
                List.of(f),
                false));
        shapes.add(
            new Shape(
                comparison + " " + type + " flat-unflat",
                call(comparison, f, a),
                List.of(a),
                List.of(f),
                false));
        shapes.add(
            new Shape(
                comparison + " " + type + " flat-flat",
                call(comparison, f, g),
                List.of(a),
                List.of(f, g),
                false));
      }
      shapes.add(
          new Shape("IS_NOT_NULL " + type, call("IS_NOT_NULL", a), List.of(a), List.of(), false));
    }
    PropertyExpression i = column("u", "i", LogicalTypeId.INT64);
    PropertyExpression j = column("u", "j", LogicalTypeId.INT64);
    PropertyExpression p = column("u", "p", LogicalTypeId.BOOL);
    PropertyExpression q = column("u", "q", LogicalTypeId.BOOL);
    PropertyExpression s = column("u", "s", LogicalTypeId.STRING);
    PropertyExpression t = column("u", "t", LogicalTypeId.STRING);
    PropertyExpression d = column("u", "d", LogicalTypeId.DATE);
    PropertyExpression fs = column("f", "s", LogicalTypeId.STRING);
    PropertyExpression fp = column("f", "p", LogicalTypeId.BOOL);
    PropertyExpression fq = column("f", "q", LogicalTypeId.BOOL);
    PropertyExpression fi = column("f", "i", LogicalTypeId.INT64);
    shapes.add(new Shape("AND bool columns", call("AND", p, q), List.of(p, q), List.of(), false));
    shapes.add(new Shape("AND unflat-flat", call("AND", p, fp), List.of(p), List.of(fp), false));
    shapes.add(new Shape("AND flat-flat", call("AND", fp, fq), List.of(p), List.of(fp, fq), false));
    shapes.add(
        new Shape(
            "AND of comparisons",
            call("AND", call("LESS_THAN", i, j), call("CONTAINS", s, Shapes.string("b"))),
            List.of(i, j, s),
            List.of(),
            false));
    shapes.add(
        new Shape(
            "nested AND with literals",
            call(
                "AND",
                call("AND", call("GREATER_THAN", i, Shapes.int64(0)), p),
                call("NOT_EQUALS", s, Shapes.string("é"))),
            List.of(i, p, s),
            List.of(),
            false));
    shapes.add(new Shape("NOT bool column", call("NOT", p), List.of(p), List.of(), false));
    shapes.add(new Shape("NOT flat", call("NOT", fp), List.of(p), List.of(fp), false));
    shapes.add(
        new Shape(
            "NOT of a comparison inside AND",
            call("AND", call("NOT", call("LESS_THAN", i, j)), call("NOT", fq)),
            List.of(i, j),
            List.of(fq),
            false));
    // Change 119: OR, IS NULL, checked INT64 arithmetic over overflow edges and zero divisors,
    // and CASE with guarded and branch-free branches.
    shapes.add(new Shape("OR columns", call("OR", p, q), List.of(p, q), List.of(), false));
    shapes.add(new Shape("OR flat", call("OR", p, fq), List.of(p), List.of(fq), false));
    shapes.add(new Shape("IS_NULL INT64", call("IS_NULL", i), List.of(i), List.of(), false));
    shapes.add(new Shape("IS_NULL STRING", call("IS_NULL", s), List.of(s), List.of(), false));
    for (String operator : List.of("+", "-", "*", "/", "%")) {
      shapes.add(
          new Shape(operator + " columns", call(operator, i, j), List.of(i, j), List.of(), false));
      shapes.add(
          new Shape(operator + " flat", call(operator, i, fi), List.of(i), List.of(fi), false));
    }
    shapes.add(new Shape("NEGATE", call("NEGATE", i), List.of(i), List.of(), false));
    shapes.add(
        new Shape(
            "arithmetic inside a comparison",
            call("GREATER_THAN", call("*", i, Shapes.int64(3)), j),
            List.of(i, j),
            List.of(),
            false));
    shapes.add(
        new Shape(
            "CASE guarded division",
            Shapes.caseOf(call("/", j, i), call("EQUALS", i, Shapes.int64(0)), Shapes.int64(0)),
            List.of(i, j),
            List.of(),
            false));
    shapes.add(
        new Shape(
            "CASE branch-free INT64",
            Shapes.caseOf(Shapes.int64(0), call("GREATER_THAN", i, j), i, p, j),
            List.of(i, j, p),
            List.of(),
            false));
    shapes.add(
        new Shape(
            "CASE as a filter",
            Shapes.caseOf(
                q,
                call("GREATER_THAN", i, Shapes.int64(0)),
                p,
                call("LESS_THAN", i, Shapes.int64(0)),
                Shapes.nullOf(LogicalTypeId.BOOL)),
            List.of(i, p, q),
            List.of(),
            false));
    shapes.add(
        new Shape(
            "CASE STRING result", Shapes.caseOf(t, p, s), List.of(p, s, t), List.of(), false));
    shapes.add(
        new Shape(
            "CASE errors in branch order",
            Shapes.caseOf(
                call("*", i, Shapes.int64(Long.MAX_VALUE)),
                call("GREATER_THAN_EQUALS", j, Shapes.int64(0)),
                call("%", i, j)),
            List.of(i, j),
            List.of(),
            false));
    shapes.add(
        new Shape(
            "CASE flat condition",
            Shapes.caseOf(call("NEGATE", i), fp, call("+", i, fi)),
            List.of(i, p),
            List.of(fp, fi),
            false));
    shapes.add(
        new Shape("CONTAINS columns", call("CONTAINS", s, t), List.of(s, t), List.of(), false));
    shapes.add(
        new Shape("CONTAINS flat needle", call("CONTAINS", s, fs), List.of(s), List.of(fs), false));
    shapes.add(
        new Shape(
            "CONTAINS empty literal",
            call("CONTAINS", s, Shapes.string("")),
            List.of(s),
            List.of(),
            false));
    // Change 135.17 (D4): the empty needle over a flat haystack, and the form the binder gives a
    // constant empty needle, IS_NOT_NULL(s) OR NULL.
    shapes.add(
        new Shape(
            "CONTAINS empty literal flat haystack",
            call("CONTAINS", fs, Shapes.string("")),
            List.of(s),
            List.of(fs),
            false));
    shapes.add(
        new Shape(
            "CONTAINS empty literal as bound",
            call("OR", call("IS_NOT_NULL", s), Shapes.nullOf(LogicalTypeId.BOOL)),
            List.of(s),
            List.of(),
            false));
    shapes.add(
        new Shape(
            "only flat inputs",
            call("LESS_THAN", fi, Shapes.int64(1)),
            List.of(i),
            List.of(fi),
            false));
    shapes.add(new Shape("TO_DATE", call("TO_DATE", s), List.of(s), List.of(), true));
    shapes.add(
        new Shape(
            "TO_DATE compared with a date",
            call("LESS_THAN_EQUALS", call("TO_DATE", s), d),
            List.of(s, d),
            List.of(),
            true));
    shapes.add(
        new Shape(
            "first error across two conversions in one AND",
            call(
                "AND",
                call("LESS_THAN", call("TO_DATE", s), d),
                call("LESS_THAN", call("TO_DATE", t), d)),
            List.of(s, t, d),
            List.of(),
            true));
    shapes.add(
        new Shape(
            "first error order across children",
            call(
                "AND",
                call("EQUALS", call("TO_DATE", t), Shapes.date(10957)),
                call("GREATER_THAN", call("TO_DATE", s), d)),
            List.of(s, t, d),
            List.of(),
            true));
    return shapes;
  }
}
