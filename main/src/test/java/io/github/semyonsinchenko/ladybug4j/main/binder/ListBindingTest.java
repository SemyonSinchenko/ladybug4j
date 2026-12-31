package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * List binding over the benchmark schema, hand-derived from the pinned native bind functions
 * ({@code src/function/list/*.cpp}, {@code src/binder/bind_expression/bind_lambda_expression.cpp}):
 * complete result types, contextual empty and null lists, lambda scoping, and the unsupported
 * boundaries. The native names, type IDs, and error messages are pinned by the binder oracle
 * corpus.
 */
class ListBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final LogicalType INT64_LIST = LogicalType.list(LogicalType.INT64);

  private static List<LogicalType> types(String query) {
    List<LogicalType> types = new java.util.ArrayList<>();
    for (BoundStatementResult.Column column :
        Binder.bind(
                BinderFixtures.parse(query),
                TestSchemas.benchmark(),
                REGISTRY,
                TestConstants.evaluator())
            .statementResult()
            .columns()) {
      types.add(column.type());
    }
    return types;
  }

  private static String binderError(String query) {
    return assertThrows(
            BinderException.class,
            () ->
                Binder.bind(
                    BinderFixtures.parse(query),
                    TestSchemas.benchmark(),
                    REGISTRY,
                    TestConstants.evaluator()),
            query)
        .getMessage();
  }

  private static String unsupported(String query) {
    return unsupported(query, TestSchemas.benchmark());
  }

  private static String unsupported(String query, CatalogSnapshot catalog) {
    return assertThrows(
            UnsupportedFeatureException.class,
            () ->
                Binder.bind(
                    BinderFixtures.parse(query), catalog, REGISTRY, TestConstants.evaluator()),
            query)
        .diagnosticId();
  }

  /** {@code Person} with the catalog-only {@code token POINTER}, a leaf no list key may hold. */
  private static CatalogSnapshot tokenCatalog() {
    CatalogSnapshot base =
        new TestCatalog()
            .node(
                "Person",
                "ID",
                TestCatalog.property("ID", LogicalTypeId.INT64),
                TestCatalog.property("token", LogicalTypeId.INT64))
            .build();
    return InMemoryTables.withPropertyType(
        base, "Person", "token", LogicalType.of(LogicalTypeId.POINTER));
  }

  @Test
  void constructorsInferNativeChildTypes() {
    assertEquals(
        List.of(
            INT64_LIST,
            INT64_LIST,
            INT64_LIST,
            LogicalType.list(INT64_LIST),
            LogicalType.array(LogicalType.INT64, 2),
            LogicalType.array(LogicalType.STRING, 2),
            LogicalType.list(LogicalType.list(LogicalType.STRING))),
        types(
            "RETURN [], [NULL], [1,NULL], [[1],[2]], array_value(1,2), array_value(NULL, NULL),"
                + " [[], ['a']]"));
    assertEquals("LBJ-binder-unsupported-types", unsupported("RETURN array_value()"));
  }

  @Test
  void extractionAndSlicesKeepOrDropTheArrayShape() {
    assertEquals(
        List.of(
            LogicalType.INT64,
            LogicalType.STRING,
            INT64_LIST,
            LogicalType.list(LogicalType.STRING),
            LogicalType.INT64),
        types(
            "RETURN [1][1], array_value('a','b')[2], [1,2][1:2],"
                + " list_slice(array_value('a','b'), 1, 1), size(array_value(1))"));
  }

  @Test
  void emptyAndNullListsTakeTheirContextsType() {
    assertEquals(
        List.of(
            LogicalType.list(LogicalType.STRING),
            LogicalType.list(LogicalType.STRING),
            LogicalType.BOOL,
            INT64_LIST,
            INT64_LIST),
        types(
            "RETURN list_concat([], ['a']), list_append([], 'a'), list_contains([], 'a'),"
                + " list_concat(NULL, NULL), range(1, 3)"));
    assertTrue(
        binderError("RETURN list_concat([1], ['a'])")
            .endsWith("Cannot bind LIST_CONCAT with parameter type INT64[] and STRING[]."));
  }

  /**
   * A {@code list_prepend} mismatch names {@code LIST_PREPEND}, where native {@code v0.22.1} names
   * {@code LIST_APPEND}. The bind rule gives {@code LIST(child)} for an {@code ARRAY} argument of
   * {@code list_append}, {@code list_prepend} and {@code list_concat} ({@code
   * ListFunctionBinderTest}), but such an operand needs native's runtime cast to {@code LIST} and
   * stays unsupported, so the query fails before any result type is visible.
   */
  @Test
  void lengthChangingFunctionsOverArrays() {
    assertEquals(
        "Binder exception: Cannot bind LIST_PREPEND with parameter type INT64[] and STRING.",
        binderError("MATCH (p:Person) RETURN list_prepend([p.ID], 'a')"));
    assertEquals(
        "Binder exception: Cannot bind LIST_PREPEND with parameter type INT64[] and STRING.",
        binderError("MATCH (p:Person) RETURN array_push_front([p.ID], 'a')"));
    assertEquals(
        "Binder exception: Cannot bind LIST_APPEND with parameter type INT64[] and STRING.",
        binderError("MATCH (p:Person) RETURN list_append([p.ID], 'a')"));
    // The type check precedes the unsupported runtime cast of the ARRAY operand.
    assertEquals(
        "Binder exception: Cannot bind LIST_PREPEND with parameter type INT64[2] and STRING.",
        binderError("MATCH (p:Person) RETURN array_prepend(array_value(p.ID, 2), 'a')"));
    assertEquals(
        "Binder exception: Cannot bind LIST_CONCAT with parameter type INT64[2] and INT64[3].",
        binderError("RETURN list_concat(array_value(1, 2), array_value(1, 2, 3))"));
    for (String query :
        List.of(
            "MATCH (p:Person) RETURN list_append(array_value(p.ID, 2), 9)",
            "MATCH (p:Person) RETURN list_prepend(array_value(p.ID, 2), 0)",
            "MATCH (p:Person) RETURN list_concat(array_value(p.ID, 2), array_value(3, 4))",
            "RETURN list_append(array_value(1, 2, 3), 9)")) {
      assertEquals("LBJ-binder-unsupported-casts", unsupported(query), query);
    }
  }

  @Test
  void lambdaVariablesStayInsideTheirBodies() {
    assertEquals(
        List.of(LogicalType.list(LogicalType.BOOL), LogicalType.list(INT64_LIST)),
        types(
            "MATCH (p:Person) RETURN list_transform([p.ID], x -> x = p.ID),"
                + " list_transform([[p.ID]], y -> list_filter(y, z -> z = p.ID))"));
    assertTrue(
        binderError("MATCH (p:Person) RETURN list_transform([p.ID], x -> x), x")
            .contains("Variable x is not in scope."));
    assertTrue(
        binderError("MATCH (p:Person) RETURN list_transform([p.ID], x -> y)")
            .contains("Variable y is not in scope."));
    // A failed body leaves the scope as it was: the next item binds the outer variable.
    assertTrue(
        binderError(
                "MATCH (p:Person) RETURN list_transform([p.ID], x -> x), list_transform([1], p ->"
                    + " p)")
            .contains("Variable p already exists."));
    assertEquals(
        List.of(INT64_LIST, LogicalType.INT64),
        types("MATCH (p:Person) RETURN list_filter([1, 2], x -> x > 1), p.ID"));
  }

  @Test
  void aNestedLambdaCannotReuseItsEnclosingParameterName() {
    assertTrue(
        binderError(
                "MATCH (p:Person) RETURN list_transform([[p.ID]], x -> list_transform(x, x -> x))")
            .contains("Variable x already exists."));
    // Sibling lambdas may reuse a name: each restores the scope when its body is bound.
    assertEquals(
        List.of(INT64_LIST, INT64_LIST),
        types("MATCH (p:Person) RETURN list_transform([1], x -> x), list_filter([1], x -> x > 0)"));
    assertEquals(
        List.of(LogicalType.list(INT64_LIST)),
        types("MATCH (p:Person) RETURN list_transform([[p.ID]], x -> list_transform(x, y -> y))"));
  }

  @Test
  void bodiesKeepTheirOwnUnsupportedDiagnostics() {
    assertEquals(
        "LBJ-binder-unsupported-expressions",
        unsupported("RETURN list_filter([1, 2], x -> all(y IN [1] WHERE x > 1))"));
    assertTrue(
        binderError("RETURN list_filter([1, 2], x -> x)")
            .endsWith("LIST_FILTER requires the result type of lambda expression be BOOL."));
  }

  @Test
  void keysAndOrderingFollowNativeKeyAdmission() {
    assertEquals(
        List.of(INT64_LIST, LogicalType.INT64, LogicalType.INT64),
        types("MATCH (p:Person) RETURN [p.ID] AS l, COUNT(*), COUNT(DISTINCT [p.ID])"));
    assertTrue(
        binderError("MATCH (p:Person) RETURN p.ID ORDER BY [p.ID]")
            .contains("Cannot order by LIST_CREATION(p.ID). Order by INT64[] is not supported."));
    assertEquals(
        "LBJ-binder-unsupported-types",
        unsupported("MATCH (p:Person) RETURN [p.token] < [p.token]", tokenCatalog()));
    assertEquals(LogicalTypeId.BOOL, types("RETURN [1] < [2]").getFirst().id());
  }

  /**
   * A constant STRING list meets a UUID list by casting each element, as native casts the list.
   * Only binding is pinned: no LIST_CONTAINS kernel over UUID elements exists yet, so the run-time
   * conversion error of an element that is no UUID is not reachable either.
   */
  @Test
  void aConstantStringListCastsElementWiseToUuid() {
    String uuid = "'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11'";
    assertEquals(
        List.of(LogicalType.BOOL),
        types("MATCH (p:Person) RETURN UUID(p.firstName) IN [" + uuid + ", NULL]"));
  }

  private static List<BoundExpression> projections(String query) {
    return ((BoundRegularQuery)
            Binder.bind(
                BinderFixtures.parse(query),
                TestSchemas.benchmark(),
                REGISTRY,
                TestConstants.evaluator()))
        .singleQueries()
        .getFirst()
        .queryParts()
        .getFirst()
        .projectionBody()
        .projectionExpressions();
  }

  @Test
  void constantListErrorsFailAtBindAsNativeFoldingDoes() {
    assertEquals(
        "Runtime exception: List extract takes 1-based position.", binderError("RETURN [1][0]"));
    // Beyond native, whose operand folds and fails first: AND drops it for the false literal, so
    // its folding error is never raised (upstream #1660). A kept operand still fails, below.
    assertEquals(
        new BoundValue.BooleanValue(false),
        ((BoundExpression.LiteralExpression)
                projections("RETURN false AND ([1][0] = 1)").getFirst())
            .value());
    assertEquals(
        "Runtime exception: List extract takes 1-based position.",
        binderError("MATCH (p:Person) RETURN ([1][0] = 1) AND true, p.ID"));
    assertEquals(
        "Runtime exception: Step of range cannot be 0.",
        binderError("RETURN size(range(1, 3, 0))"));
    assertEquals(
        "Runtime exception: list_extract(list, index): index=3 is out of range.",
        binderError("RETURN [10, 20][3] > 1"));
  }

  @Test
  void scalarListConstantsFoldToLiteralsAndListValuesStayBound() {
    List<BoundExpression> folded =
        projections("RETURN [10, 20][2], size([1, 2, 3]), 2 IN [1, 2], [1] < [2], [1, 2]");
    assertEquals(
        List.of(
            BoundValue.IntegerValue.int64(20),
            BoundValue.IntegerValue.int64(3),
            new BoundValue.BooleanValue(true),
            new BoundValue.BooleanValue(true)),
        folded.subList(0, 4).stream()
            .map(e -> ((BoundExpression.LiteralExpression) e).value())
            .toList());
    // Native folds every constant into a literal with a fresh ID; a list value keeps its bound
    // form here but consumes the ID, so the literal after it carries native's ID.
    assertTrue(folded.get(4) instanceof BoundExpression.ScalarFunctionExpression);
    List<BoundExpression> after = projections("RETURN [1, 2], 3");
    // Native: 1 -> _0_1, 2 -> _1_2, the folded [1,2] -> _2_..., 3 -> _3_3.
    assertEquals("_3_3", ((BoundExpression.LiteralExpression) after.get(1)).uniqueName());
  }
}
