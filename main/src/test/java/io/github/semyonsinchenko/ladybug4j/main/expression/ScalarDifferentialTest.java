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
    // Per type: six comparisons in four input forms, and IS_NOT_NULL; then sixteen mixed shapes
    // and change 119's twenty-two; then per integer width of change 121 six comparisons in two
    // input forms, five arithmetic operators, negation, and a narrowing and a widening cast; then
    // per floating type of change 122 the same comparisons, arithmetic and negation, casts to
    // INT8, UINT64, DOUBLE and FLOAT, and ^ over DOUBLE.
    assertEquals(
        TYPES.size() * (COMPARISONS.size() * 4 + 1)
            + 16
            + 22
            + INTEGER_WIDTHS.size() * (COMPARISONS.size() * 2 + 5 + 1 + 2)
            + FLOATING.size() * (COMPARISONS.size() * 2 + 5 + 1 + 4)
            + 1,
        shapes().size());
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
   * Change 122: per floating type, the comparisons unflat and flat, the unchecked arithmetic, the
   * negation, casts to a narrow and a wide integer type and to both floating types, and {@code ^};
   * the values include NaN of both signs, signed zeros, infinities and halves, so NaN rules and
   * cast failures and their row order are compared too.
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
