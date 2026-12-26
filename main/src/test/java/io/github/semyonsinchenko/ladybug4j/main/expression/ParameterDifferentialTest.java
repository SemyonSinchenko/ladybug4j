package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RandomBatch;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

/**
 * Query parameters in filters, projections, CASE and lambda bodies through the vector evaluators
 * and the generated stages, against the row oracle reading the same values.
 */
@Timeout(600)
@Tag("slow")
class ParameterDifferentialTest {

  private static final Utf8ConstantPool STRINGS = new Utf8ConstantPool();

  private record Case(String query, Map<String, BoundValue> values) {}

  private static Map<String, BoundValue> values(Object... namesAndValues) {
    Map<String, BoundValue> values = new LinkedHashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      Object value = namesAndValues[i + 1];
      values.put(
          (String) namesAndValues[i],
          switch (value) {
            case null -> new BoundValue.NullValue();
            case Long l -> BoundValue.IntegerValue.int64(l);
            case Boolean b -> new BoundValue.BooleanValue(b);
            case String s -> new BoundValue.StringValue(STRINGS.encode(s));
            case Integer days -> new BoundValue.DateValue(days);
            case BoundValue bound -> bound;
            default -> throw new IllegalArgumentException(value.toString());
          });
    }
    return values;
  }

  private static final List<Case> CASES =
      List.of(
          new Case(
              "MATCH (p:Person) WHERE p.ID > $min AND p.firstName CONTAINS $s RETURN p.ID",
              values("min", 3L, "s", "a")),
          new Case(
              "MATCH (p:Person) WHERE p.birthday >= $d OR $flag RETURN p.ID",
              values("d", 5000, "flag", false)),
          new Case("MATCH (p:Person) WHERE p.ID = $n RETURN p.ID", values("n", null)),
          new Case(
              "MATCH (p:Person) RETURN p.ID + $a, p.birthday = $d, p.firstName = $s",
              values("a", 7L, "d", 0, "s", "")),
          new Case(
              "MATCH (p:Person) RETURN CASE WHEN p.ID > $min THEN $a ELSE p.ID END",
              values("min", 10L, "a", -1L)),
          // Timestamp parameters, compared with a column of their type, and cast to
          // native's common type with a DATE column or a column of another unit.
          new Case(
              "MATCH (p:Person) WHERE p.creationDate > $t RETURN p.ID",
              values("t", new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, -1001L))),
          new Case(
              "MATCH (p:Person) WHERE p.birthday < $tz RETURN p.creationDate = $ns,"
                  + " p.creationDate >= $sec",
              values(
                  "tz",
                  new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, 86_400_000_001L),
                  "ns",
                  new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_NS, -1_000_999L),
                  "sec",
                  new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_SEC, -2L))),
          new Case(
              "MATCH (p:Person) RETURN size(list_filter([1, 2, 3], x -> x > p.ID + $a)),"
                  + " any(x IN [1, 2] WHERE x = p.ID - $a)",
              values("a", 2L)));

  @TestFactory
  Stream<DynamicTest> parametersAgreeWithTheRowOracle() {
    List<DynamicTest> tests = new ArrayList<>();
    for (Case testCase : CASES) {
      ParameterValues values = ParameterValues.of(testCase.values());
      BoundRegularQuery query =
          (BoundRegularQuery)
              Binder.bind(
                  BinderFixtures.parse(testCase.query()),
                  TestSchemas.benchmark(),
                  FunctionRegistry.builtIn(),
                  TestConstants.evaluator(),
                  values);
      List<String> names = query.parameterSignature().names();
      for (BoundExpression expression : BoundQueries.expressions(query).all()) {
        if (BoundQueries.leaves(expression).isEmpty()) {
          continue;
        }
        tests.add(
            DynamicTest.dynamicTest(
                expression.render(),
                () -> {
                  List<RandomBatch.Column> columns = new ArrayList<>();
                  for (BoundExpression leaf : BoundQueries.leaves(expression).values()) {
                    columns.add(new RandomBatch.Column(leaf.uniqueName(), leaf.type().id()));
                  }
                  Differential.Stats stats =
                      Differential.check(
                          expression,
                          columns,
                          List.of(),
                          false,
                          Differential.SEEDS,
                          UnaryOperator.identity(),
                          names,
                          values);
                  assertTrue(stats.rows() > 0, expression.render() + " compared no rows");
                }));
      }
    }
    return tests.stream();
  }
}
