package io.github.semyonsinchenko.ladybug4j.main.binder;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LambdaExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ParameterExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterSignature;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Change 120 "Parameter binding", "Parameters are never constant", "Missing and unused parameters"
 * and parameter {@code SKIP}/{@code LIMIT} over an in-memory catalog.
 */
class ParameterBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final Utf8ConstantPool STRINGS = new Utf8ConstantPool();

  private static final CatalogSnapshot CATALOG =
      InMemoryTables.withPropertyType(
          new TestCatalog()
              .node(
                  "Person",
                  "ID",
                  property("ID", LogicalTypeId.INT64),
                  property("name", LogicalTypeId.STRING))
              .rel("knows", "Person", "Person")
              .node(
                  "T",
                  "id",
                  property("id", LogicalTypeId.INT64),
                  property("values", LogicalTypeId.STRING))
              .build(),
          "T",
          "values",
          LogicalType.list(LogicalType.INT64));

  /** Values from alternating names and values: Long, Boolean, String, Integer days, or null. */
  private static ParameterValues values(Object... namesAndValues) {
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
            default -> throw new IllegalArgumentException(value.toString());
          });
    }
    return ParameterValues.of(values);
  }

  private static BoundRegularQuery bind(String query, ParameterValues values) {
    return (BoundRegularQuery)
        Binder.bind(
            BinderFixtures.parse(query), CATALOG, REGISTRY, TestConstants.evaluator(), values);
  }

  private static String binderError(String query, ParameterValues values) {
    return assertThrows(BinderException.class, () -> bind(query, values)).getMessage();
  }

  private static NormalizedQueryPart part(BoundRegularQuery query, int index) {
    return query.singleQueries().get(0).queryParts().get(index);
  }

  private static List<BoundExpression> items(BoundRegularQuery query) {
    List<NormalizedQueryPart> parts = query.singleQueries().get(0).queryParts();
    return parts.get(parts.size() - 1).projectionBody().projectionExpressions();
  }

  private static BoundExpression predicate(BoundRegularQuery query) {
    return ((BoundMatchClause) part(query, 0).readingClauses().get(0)).predicate().orElseThrow();
  }

  private static List<String> columns(BoundRegularQuery query) {
    List<String> columns = new ArrayList<>();
    for (BoundStatementResult.Column column : query.statementResult().columns()) {
      columns.add(column.name() + ":" + column.type());
    }
    return columns;
  }

  @Test
  void typedParameterInAComparison() {
    BoundRegularQuery query =
        bind("MATCH (a:Person) WHERE a.ID = $id RETURN a.ID", values("id", 7L));
    ScalarFunctionExpression equals =
        assertInstanceOf(ScalarFunctionExpression.class, predicate(query));
    assertEquals(ExpressionType.EQUALS, equals.expressionType());
    assertEquals(
        List.of(LogicalTypeId.INT64, LogicalTypeId.INT64), equals.overload().parameterTypes());
    assertInstanceOf(PropertyExpression.class, equals.children().get(0));
    ParameterExpression id = assertInstanceOf(ParameterExpression.class, equals.children().get(1));
    assertEquals("$id", id.uniqueName());
    assertEquals("$id", id.render());
    assertEquals(LogicalType.INT64, id.type());
    assertEquals(0, id.index());
    assertFalse(id.nullable());
    assertEquals(
        new ParameterSignature(List.of("id"), List.of(LogicalType.INT64)),
        query.parameterSignature());
    assertFalse(query.valueDependent());
  }

  @Test
  void columnNameAndType() {
    BoundRegularQuery query = bind("RETURN $x, $x AS y", values("x", 15000));
    assertEquals(List.of("$x:DATE", "y:DATE"), columns(query));
  }

  @Test
  void untypedNullTakesItsTypeFromContext() {
    BoundRegularQuery query =
        bind("MATCH (a:Person) WHERE a.ID = $id RETURN a.ID", values("id", null));
    ScalarFunctionExpression equals =
        assertInstanceOf(ScalarFunctionExpression.class, predicate(query));
    ParameterExpression id = assertInstanceOf(ParameterExpression.class, equals.children().get(1));
    assertEquals(LogicalType.INT64, id.type());
    assertTrue(id.nullable());
    assertEquals(
        new ParameterSignature(List.of("id"), List.of(LogicalType.ANY)),
        query.parameterSignature());
    // A projected untyped null becomes STRING, as native's default type solver makes it.
    assertEquals(List.of("$n:STRING"), columns(bind("RETURN $n", values("n", null))));
  }

  @Test
  void parameterInsideASubquery() {
    BoundRegularQuery query =
        bind(
            "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID = $id }"
                + " AND a.ID <> $id RETURN a.ID",
            values("id", 3L));
    ScalarFunctionExpression and =
        assertInstanceOf(ScalarFunctionExpression.class, predicate(query));
    SubqueryExpression exists = assertInstanceOf(SubqueryExpression.class, and.children().get(0));
    BoundExpression inner = exists.predicate().children().get(1);
    BoundExpression outer = and.children().get(1).children().get(1);
    assertEquals(inner, outer);
    assertEquals(((ParameterExpression) inner).index(), ((ParameterExpression) outer).index());
  }

  @Test
  void noFoldingOverAParameter() {
    BoundRegularQuery query = bind("RETURN $a + 1", values("a", 1L));
    ScalarFunctionExpression plus =
        assertInstanceOf(ScalarFunctionExpression.class, items(query).get(0));
    assertInstanceOf(ParameterExpression.class, plus.children().get(0));
    assertEquals(List.of("+($a,1):INT64"), columns(query));
  }

  @Test
  void noSimplificationOverAParameter() {
    BoundRegularQuery query =
        bind("MATCH (a:Person) WHERE $flag AND a.ID > 0 RETURN a.ID", values("flag", true));
    ScalarFunctionExpression and =
        assertInstanceOf(ScalarFunctionExpression.class, predicate(query));
    assertEquals(ExpressionType.AND, and.expressionType());
    assertEquals(2, and.children().size());
    assertInstanceOf(ParameterExpression.class, and.children().get(0));
  }

  @Test
  void bindingIsValueIndependent() {
    String text =
        "MATCH (a:Person) WHERE a.ID = $id AND a.name CONTAINS $prefix RETURN a.ID, $id + 1"
            + " ORDER BY a.ID LIMIT 5";
    BoundRegularQuery first = bind(text, values("id", 1L, "prefix", "A"));
    BoundRegularQuery second = bind(text, values("id", 99L, "prefix", "Zed"));
    assertEquals(first, second);
    assertEquals(BoundStatementRenderer.render(first), BoundStatementRenderer.render(second));
  }

  @Test
  void missingParameter() {
    BinderException missing =
        assertThrows(
            BinderException.class,
            () -> bind("MATCH (a:Person) WHERE a.ID = $n RETURN a.ID", ParameterValues.empty()));
    assertEquals("Parameter n not found.", missing.getMessage());
    assertEquals(30, missing.span().startOffset());
  }

  @Test
  void severalMissingParametersNameTheFirstInSourceOrder() {
    assertEquals("Parameter b not found.", binderError("RETURN $b, $a", ParameterValues.empty()));
    assertEquals("Parameter a not found.", binderError("RETURN $b, $a", values("b", 1L)));
  }

  @Test
  void unusedValueIsIgnored() {
    BoundRegularQuery query = bind("RETURN $a", values("a", 1L, "z", "unused"));
    assertEquals(List.of("$a:INT64"), columns(query));
    assertEquals(List.of("a"), query.parameterSignature().names());
  }

  @Test
  void queryParameterInALambdaBody() {
    BoundRegularQuery query =
        bind("MATCH (n:T) RETURN list_filter(n.values, x -> x > $min)", values("min", 2L));
    ScalarFunctionExpression filter =
        assertInstanceOf(ScalarFunctionExpression.class, items(query).get(0));
    LambdaExpression lambda = assertInstanceOf(LambdaExpression.class, filter.children().get(1));
    BoundExpression body = lambda.body();
    ParameterExpression min = assertInstanceOf(ParameterExpression.class, body.children().get(1));
    assertEquals("min", min.name());
  }

  @Test
  void parameterLimit() {
    BoundRegularQuery query =
        bind("MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT $n", values("n", 3L));
    assertEquals(OptionalLong.of(3), part(query, 0).projectionBody().limit());
    assertTrue(query.valueDependent());
    assertEquals(
        OptionalLong.of(4),
        part(bind("MATCH (p:Person) RETURN p.ID SKIP $s", values("s", 4L)), 0)
            .projectionBody()
            .skip());
  }

  @Test
  void invalidParameterLimit() {
    String text = "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT $n";
    String message =
        "Runtime exception: The number of rows to skip/limit must be a non-negative integer.";
    assertEquals(message, binderError(text, values("n", -1L)));
    assertEquals(message, binderError(text, values("n", "3")));
    assertEquals(
        "Runtime exception: Cannot evaluate $n as a valid limit number.",
        binderError(text, values("n", null)));
  }

  @Test
  void illTypedParameter() {
    assertEquals(
        "Binder exception: Expression $id has data type STRING but expected INT64. Implicit cast"
            + " is not supported.",
        binderError("RETURN [1, $id]", values("id", "1")));
    assertEquals(
        "Binder exception: Type Mismatch: Cannot compare types INT64 and BOOL",
        binderError("MATCH (a:Person) WHERE a.ID = $id RETURN a.ID", values("id", true)));
  }

  @Test
  void parameterThatNeedsARuntimeCast() {
    assertEquals(
        "LBJ-binder-unsupported-casts",
        assertThrows(
                UnsupportedFeatureException.class,
                () -> bind("MATCH (a:Person) WHERE a.ID = $id RETURN a.ID", values("id", "1")))
            .diagnosticId());
  }

  @Test
  void queryParameterInAQuantifierBody() {
    BoundRegularQuery query = bind("RETURN all(x IN [1, 2] WHERE x > $p)", values("p", 0L));
    assertEquals(List.of("p"), query.parameterSignature().names());
  }
}
