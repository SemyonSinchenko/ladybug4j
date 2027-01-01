package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.call;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.cast;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.column;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.generated;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RandomBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

/**
 * Scenario "Casts from and to STRING agree with the row oracle": seeded columns of every scalar
 * type the casts read, with extremes and nulls, rendered as text, parsed back to every numeric,
 * decimal and boolean target, and seeded non-numeric text parsed to fail. Each seed compares the
 * independent row oracle (regular expressions, BigDecimal, the JDK parsers and {@code java.time})
 * with the interpreted evaluators on values, nulls, selections, flat and unflat inputs, and the
 * first error and its row.
 */
@Tag("slow")
@Timeout(600)
class TextCastDifferentialTest {

  private static final LogicalType DECIMAL_4_1 = LogicalType.decimal(4, 1);
  private static final LogicalType DECIMAL_9_2 = LogicalType.decimal(9, 2);
  private static final LogicalType DECIMAL_18_3 = LogicalType.decimal(18, 3);
  private static final LogicalType DECIMAL_38_5 = LogicalType.decimal(38, 5);

  private static final List<LogicalTypeId> NUMBERS =
      List.of(
          LogicalTypeId.BOOL,
          LogicalTypeId.INT8,
          LogicalTypeId.INT16,
          LogicalTypeId.INT32,
          LogicalTypeId.INT64,
          LogicalTypeId.UINT8,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT64,
          LogicalTypeId.INT128,
          LogicalTypeId.UINT128,
          LogicalTypeId.FLOAT,
          LogicalTypeId.DOUBLE);

  private static final List<LogicalType> TARGETS =
      List.of(
          LogicalType.of(LogicalTypeId.INT8),
          LogicalType.of(LogicalTypeId.INT64),
          LogicalType.of(LogicalTypeId.UINT8),
          LogicalType.of(LogicalTypeId.UINT64),
          LogicalType.of(LogicalTypeId.INT128),
          LogicalType.of(LogicalTypeId.UINT128),
          LogicalType.of(LogicalTypeId.FLOAT),
          LogicalType.of(LogicalTypeId.DOUBLE),
          DECIMAL_4_1,
          DECIMAL_18_3,
          DECIMAL_38_5);

  private record Shape(String name, BoundExpression expression, List<PropertyExpression> columns) {}

  private static List<Shape> shapes() {
    List<Shape> shapes = new ArrayList<>();
    for (LogicalTypeId type : NUMBERS) {
      PropertyExpression x = column("u", "x", type);
      BoundExpression text = call("_CAST_TO_STRING", x);
      shapes.add(new Shape(type + " to text", text, List.of(x)));
      if (type == LogicalTypeId.BOOL) {
        shapes.add(
            new Shape(
                "BOOL round trip", cast(text, LogicalType.of(LogicalTypeId.BOOL)), List.of(x)));
        continue;
      }
      // Integers and %f texts parse back; narrower targets fail on the first row out of range.
      for (LogicalType target : TARGETS) {
        shapes.add(new Shape(type + " to text to " + target, cast(text, target), List.of(x)));
      }
    }
    for (LogicalType decimal : List.of(DECIMAL_4_1, DECIMAL_9_2, DECIMAL_18_3, DECIMAL_38_5)) {
      PropertyExpression x = column("u", "x", decimal);
      BoundExpression text = call("_DECIMAL_TO_TEXT", x);
      shapes.add(new Shape(decimal + " to text", text, List.of(x)));
      for (LogicalType target : TARGETS) {
        shapes.add(new Shape(decimal + " to text to " + target, cast(text, target), List.of(x)));
      }
    }
    PropertyExpression date = column("u", "d", LogicalTypeId.DATE);
    shapes.add(new Shape("DATE to text", call("_DATE_TO_TEXT", date), List.of(date)));
    for (LogicalTypeId type :
        List.of(
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP_TZ,
            LogicalTypeId.TIMESTAMP_NS,
            LogicalTypeId.TIMESTAMP_MS,
            LogicalTypeId.TIMESTAMP_SEC)) {
      PropertyExpression timestamp = column("u", "t", type);
      shapes.add(
          new Shape(
              type + " to text",
              call("_" + type.name() + "_TO_TEXT", timestamp),
              List.of(timestamp)));
    }
    // Seeded words, dates and empty text: every target fails on the first non-null row.
    PropertyExpression words = column("u", "s", LogicalTypeId.STRING);
    for (LogicalType target : TARGETS) {
      shapes.add(new Shape("STRING to " + target, cast(words, target), List.of(words)));
    }
    shapes.add(
        new Shape(
            "STRING to BOOL", cast(words, LogicalType.of(LogicalTypeId.BOOL)), List.of(words)));
    // A filter over a parsed value: the comparison casts the text to the column's type.
    PropertyExpression n = column("u", "n", LogicalTypeId.INT64);
    PropertyExpression m = column("u", "m", LogicalTypeId.INT64);
    shapes.add(
        new Shape(
            "filter over a parsed value",
            call(
                "LESS_THAN",
                cast(call("_CAST_TO_STRING", n), LogicalType.of(LogicalTypeId.INT64)),
                m),
            List.of(n, m)));
    return shapes;
  }

  @TestFactory
  Stream<DynamicTest> everyTextCastAgreesWithTheRowOracle() {
    return shapes().stream()
        .map(
            shape ->
                DynamicTest.dynamicTest(
                    shape.name(),
                    () -> {
                      List<RandomBatch.Column> columns = new ArrayList<>();
                      for (PropertyExpression property : shape.columns()) {
                        columns.add(generated(property));
                      }
                      Differential.Stats stats =
                          Differential.check(
                              shape.expression(),
                              columns,
                              List.of(),
                              false,
                              Differential.SEEDS,
                              UnaryOperator.identity());
                      assertTrue(
                          stats.rows() > 0 || stats.failedSeeds() > 0,
                          shape.name() + " compared nothing");
                    }));
  }
}
