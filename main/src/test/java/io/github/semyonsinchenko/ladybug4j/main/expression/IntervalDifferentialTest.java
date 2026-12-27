package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.call;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.column;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.generated;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RandomBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

/**
 * Scenario "Interval tier differential": seeded {@code INTERVAL}, {@code DATE}, {@code TIMESTAMP}
 * and {@code INT64} columns, with field extremes, nulls and equal values of different spelling,
 * through every interval operator. Each seed compares the independent row oracle, the interpreted
 * evaluators and the eager generated stage on values, the three raw fields, nulls, all selection
 * forms, flat and unflat inputs, and the first error and its row. Adaptive execution runs a batch
 * on one of those two paths; {@code IntervalQueriesTest} covers the switch end to end.
 */
@Timeout(600)
class IntervalDifferentialTest {

  private static final List<String> COMPARISONS =
      List.of(
          "EQUALS",
          "NOT_EQUALS",
          "LESS_THAN",
          "LESS_THAN_EQUALS",
          "GREATER_THAN",
          "GREATER_THAN_EQUALS");

  private static final PropertyExpression A = column("u", "a", LogicalTypeId.INTERVAL);
  private static final PropertyExpression B = column("u", "b", LogicalTypeId.INTERVAL);
  private static final PropertyExpression F = column("f", "a", LogicalTypeId.INTERVAL);
  private static final PropertyExpression G = column("f", "b", LogicalTypeId.INTERVAL);
  private static final PropertyExpression N = column("u", "n", LogicalTypeId.INT64);
  private static final PropertyExpression D = column("u", "d", LogicalTypeId.DATE);
  private static final PropertyExpression E = column("u", "e", LogicalTypeId.DATE);
  private static final PropertyExpression T = column("u", "t", LogicalTypeId.TIMESTAMP);
  private static final PropertyExpression S = column("u", "s", LogicalTypeId.TIMESTAMP);

  private record Shape(
      String name,
      BoundExpression expression,
      List<PropertyExpression> unflat,
      List<PropertyExpression> flat) {}

  private static Shape unflat(String name, BoundExpression shape, PropertyExpression... columns) {
    return new Shape(name, shape, List.of(columns), List.of());
  }

  private static List<Shape> shapes() {
    List<Shape> shapes = new ArrayList<>();
    for (String comparison : COMPARISONS) {
      shapes.add(unflat(comparison + " unflat-unflat", call(comparison, A, B), A, B));
      shapes.add(
          new Shape(comparison + " unflat-flat", call(comparison, A, F), List.of(A), List.of(F)));
      shapes.add(
          new Shape(comparison + " flat-unflat", call(comparison, F, A), List.of(A), List.of(F)));
      shapes.add(
          new Shape(comparison + " flat-flat", call(comparison, F, G), List.of(A), List.of(F, G)));
      shapes.add(
          unflat(comparison + " constant", call(comparison, A, Shapes.interval(1, 0, 0)), A));
    }
    shapes.add(unflat("+ interval", call("+", A, B), A, B));
    shapes.add(unflat("- interval", call("-", A, B), A, B));
    shapes.add(new Shape("+ unflat-flat", call("+", A, F), List.of(A), List.of(F)));
    shapes.add(new Shape("- flat-unflat", call("-", F, A), List.of(A), List.of(F)));
    shapes.add(unflat("* factor", call("*", A, N), A, N));
    shapes.add(unflat("factor *", call("*", N, A), N, A));
    shapes.add(unflat("/ divisor", call("/", A, N), A, N));
    shapes.add(unflat("/ constant", call("/", A, Shapes.int64(-7)), A));
    shapes.add(unflat("/ zero", call("/", A, Shapes.int64(0)), A));
    shapes.add(unflat("date + interval", call("+", D, A), D, A));
    shapes.add(unflat("interval + date", call("+", A, D), A, D));
    shapes.add(unflat("date - interval", call("-", D, A), D, A));
    shapes.add(unflat("timestamp + interval", call("+", T, A), T, A));
    shapes.add(unflat("interval + timestamp", call("+", A, T), A, T));
    shapes.add(unflat("timestamp - interval", call("-", T, A), T, A));
    shapes.add(unflat("date - date", call("-", D, E), D, E));
    shapes.add(unflat("timestamp - timestamp", call("-", T, S), T, S));
    shapes.add(
        unflat(
            "filter over arithmetic",
            call("GREATER_THAN", call("+", A, B), Shapes.interval(0, 1, 0)),
            A,
            B));
    shapes.add(
        unflat(
            "date comparison after arithmetic",
            call("LESS_THAN", call("+", D, A), call("-", E, B)),
            D,
            A,
            E,
            B));
    shapes.add(unflat("IS NULL", call("IS_NULL", A), A));
    shapes.add(unflat("IS NOT NULL", call("IS_NOT_NULL", A), A));
    return shapes;
  }

  private static List<RandomBatch.Column> columns(List<PropertyExpression> properties) {
    List<RandomBatch.Column> columns = new ArrayList<>();
    for (PropertyExpression property : properties) {
      columns.add(generated(property));
    }
    return columns;
  }

  @TestFactory
  Stream<DynamicTest> everyIntervalOperatorAgreesOnEveryTier() {
    return shapes().stream()
        .map(
            shape ->
                DynamicTest.dynamicTest(
                    shape.name(),
                    () -> {
                      Differential.Stats stats =
                          Differential.check(
                              shape.expression(),
                              columns(shape.unflat()),
                              columns(shape.flat()),
                              false,
                              Differential.SEEDS,
                              UnaryOperator.identity());
                      assertTrue(
                          stats.rows() > 0 || stats.failedSeeds() > 0,
                          shape.name() + " compared nothing");
                    }));
  }

  /** The seeds reach both outcomes of an operator that can fail: values and first errors. */
  @Test
  void failingOperatorsReachValuesAndErrors() {
    for (BoundExpression shape :
        List.of(
            call("+", A, B),
            call("-", A, B),
            call("*", A, N),
            call("/", A, N),
            call("+", D, A),
            call("-", D, A),
            call("+", T, A),
            call("-", T, A))) {
      List<PropertyExpression> leaves = new ArrayList<>();
      for (BoundExpression child : shape.children()) {
        leaves.add((PropertyExpression) child);
      }
      Differential.Stats stats =
          Differential.check(
              shape,
              columns(leaves),
              List.of(),
              false,
              Differential.SEEDS,
              UnaryOperator.identity());
      assertTrue(stats.rows() > 0, shape.render() + " compared no values");
      assertTrue(stats.failedSeeds() > 0, shape.render() + " never failed");
    }
  }

  /** Scenario "Parameter in a fused stage": both words come from the constant slot. */
  @Test
  void aParameterOperandAgreesOnEveryTier() {
    for (BoundValue.IntervalValue value :
        List.of(
            new BoundValue.IntervalValue(1, 0, 0),
            new BoundValue.IntervalValue(0, 30, 0),
            new BoundValue.IntervalValue(Integer.MAX_VALUE, -1, Long.MIN_VALUE))) {
      ParameterValues parameters = ParameterValues.of(Map.of("p", value));
      BoundExpression.ParameterExpression parameter =
          new BoundExpression.ParameterExpression(
              "p",
              0,
              LogicalType.of(LogicalTypeId.INTERVAL),
              true,
              null,
              new SourceSpan(0, 1, 1, 0));
      for (BoundExpression shape :
          List.of(call("LESS_THAN", A, parameter), call("+", A, parameter))) {
        Differential.check(
            shape,
            columns(List.of(A)),
            List.of(),
            false,
            Differential.SEEDS,
            UnaryOperator.identity(),
            List.of("p"),
            parameters);
      }
    }
  }
}
