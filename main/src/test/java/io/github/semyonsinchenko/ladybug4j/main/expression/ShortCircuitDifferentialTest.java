package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.call;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.caseOf;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.column;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

/**
 * Change 135.15, design D2: {@code AND} and {@code OR} whose right operand may raise, with false,
 * true and null left operands, nested in each other, in {@code NOT} and around {@code CASE}, over
 * random batches of every selection form; the interpreted evaluators and the eager generated stages
 * agree with the row reference evaluator on values, nulls, filter selections and the first error. A
 * flat right operand that may raise keeps its region scalar and is covered by the generated-region
 * semantics tests.
 */
@Timeout(600)
class ShortCircuitDifferentialTest {

  private record Shape(
      String name,
      BoundExpression expression,
      List<PropertyExpression> unflat,
      List<PropertyExpression> flat) {}

  private static List<Shape> shapes() {
    PropertyExpression p = column("u", "p", LogicalTypeId.BOOL);
    PropertyExpression q = column("u", "q", LogicalTypeId.BOOL);
    PropertyExpression s = column("u", "s", LogicalTypeId.STRING);
    PropertyExpression t = column("u", "t", LogicalTypeId.STRING);
    PropertyExpression d = column("u", "d", LogicalTypeId.DATE);
    PropertyExpression fp = column("f", "p", LogicalTypeId.BOOL);
    BoundExpression sBefore = call("LESS_THAN", call("TO_DATE", s), d);
    BoundExpression tAfter = call("GREATER_THAN_EQUALS", call("TO_DATE", t), d);
    return List.of(
        new Shape(
            "AND with a fallible right", call("AND", p, sBefore), List.of(p, s, d), List.of()),
        new Shape("OR with a fallible right", call("OR", p, sBefore), List.of(p, s, d), List.of()),
        new Shape(
            "AND of two fallible operands",
            call("AND", tAfter, sBefore),
            List.of(s, t, d),
            List.of()),
        new Shape(
            "OR of two fallible operands",
            call("OR", tAfter, sBefore),
            List.of(s, t, d),
            List.of()),
        new Shape(
            "OR of short-circuit ANDs",
            call("OR", call("AND", p, sBefore), call("AND", q, tAfter)),
            List.of(p, q, s, t, d),
            List.of()),
        new Shape(
            "AND of a short-circuit OR",
            call("AND", call("OR", p, sBefore), call("OR", q, tAfter)),
            List.of(p, q, s, t, d),
            List.of()),
        new Shape(
            "NOT of a short-circuit OR",
            call("NOT", call("OR", p, sBefore)),
            List.of(p, s, d),
            List.of()),
        new Shape(
            "AND with a CASE right",
            call("AND", p, caseOf(tAfter, q, sBefore)),
            List.of(p, q, s, t, d),
            List.of()),
        new Shape(
            "CASE over short-circuit operands",
            caseOf(call("OR", q, tAfter), call("AND", p, sBefore), Shapes.literalBool(true)),
            List.of(p, q, s, t, d),
            List.of()),
        new Shape(
            "flat left, fallible unflat right",
            call("AND", fp, sBefore),
            List.of(s, d),
            List.of(fp)));
  }

  @TestFactory
  Stream<DynamicTest> everyShortCircuitShapeAgreesWithTheRowOracle() {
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
                              true,
                              Differential.SEEDS,
                              UnaryOperator.identity());
                      assertTrue(stats.rows() > 0, shape.name() + " compared no rows");
                      assertTrue(stats.failedSeeds() > 0, shape.name() + " never failed");
                      assertTrue(
                          stats.failedSeeds() < Differential.SEEDS,
                          shape.name() + " always failed");
                    }));
  }
}
