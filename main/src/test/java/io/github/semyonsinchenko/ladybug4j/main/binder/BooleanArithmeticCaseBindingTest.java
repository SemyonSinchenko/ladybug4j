package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.CaseExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Binding of OR, IS NULL, simplification, INT64 arithmetic and CASE over the benchmark schema. */
class BooleanArithmeticCaseBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery)
        Binder.bind(
            BinderFixtures.parse(query),
            BinderFixtures.benchmarkSnapshot(),
            REGISTRY,
            TestConstants.evaluator());
  }

  private static List<BoundExpression> items(BoundRegularQuery query) {
    return query
        .singleQueries()
        .get(0)
        .queryParts()
        .get(0)
        .projectionBody()
        .projectionExpressions();
  }

  private static List<String> columns(BoundRegularQuery query) {
    List<String> columns = new ArrayList<>();
    for (BoundStatementResult.Column column : query.statementResult().columns()) {
      columns.add(column.name() + ":" + column.type());
    }
    return columns;
  }

  private static BoundExpression predicate(BoundRegularQuery query) {
    return ((BoundMatchClause)
            query.singleQueries().get(0).queryParts().get(0).readingClauses().get(0))
        .predicate()
        .orElseThrow();
  }

  private static String unsupported(String query) {
    return assertThrows(UnsupportedFeatureException.class, () -> bind(query)).diagnosticId();
  }

  private static String binderError(String query) {
    return assertThrows(BinderException.class, () -> bind(query)).getMessage();
  }

  /** The expression ID of a native unique name {@code _<id>_<text>}. */
  private static int id(BoundExpression expression) {
    String name = expression.uniqueName();
    return Integer.parseInt(name.substring(1, name.indexOf('_', 1)));
  }

  @Test
  void orOverComparisons() {
    BoundExpression predicate =
        predicate(bind("MATCH (p:Person) WHERE p.ID = 1 OR p.ID = 2 RETURN p.ID"));
    ScalarFunctionExpression or = assertInstanceOf(ScalarFunctionExpression.class, predicate);
    assertEquals(ExpressionType.OR, or.expressionType());
    assertEquals(ScalarImplementation.OR, or.overload().scalarImplementation());
    assertEquals(LogicalType.BOOL, or.type());
    assertEquals(ExpressionType.EQUALS, or.children().get(0).expressionType());
    assertEquals(
        "OR(" + or.children().get(0).uniqueName() + "," + or.children().get(1).uniqueName() + ")",
        or.uniqueName());
    assertTrue(or.nullable());
  }

  @Test
  void orOverANonBooleanOperand() {
    assertEquals(
        "Binder exception: Expression p.ID has data type INT64 but expected BOOL. Implicit cast is"
            + " not supported.",
        binderError("MATCH (p:Person) RETURN p.ID OR true"));
  }

  @Test
  void isNullColumnName() {
    BoundRegularQuery query = bind("MATCH (p:Person) RETURN p.ID IS NULL");
    assertEquals(List.of("IS_NULL(p.ID):BOOL"), columns(query));
    assertFalse(items(query).get(0).nullable());
  }

  @Test
  void orAndNotSimplification() {
    BoundRegularQuery query =
        bind(
            "MATCH (p:Person) RETURN p.ID > 1 OR true, false OR p.ID > 1, NOT NOT p.ID > 1, NOT"
                + " true");
    assertEquals(
        List.of(
            "True:BOOL", "GREATER_THAN(p.ID,1):BOOL", "GREATER_THAN(p.ID,1):BOOL", "False:BOOL"),
        columns(query));
    assertInstanceOf(LiteralExpression.class, items(query).get(0));
    assertEquals(ExpressionType.GREATER_THAN, items(query).get(2).expressionType());
  }

  @Test
  void simplifiedOperandIsNeverBound() {
    BoundRegularQuery query = bind("MATCH (p:Person) WHERE p.ID / 0 = 1 OR true RETURN p.ID");
    // The division survives only as dead text; no function over it remains in the plan.
    BoundMatchClause match =
        (BoundMatchClause) query.singleQueries().get(0).queryParts().get(0).readingClauses().get(0);
    match.predicate().ifPresent(predicate -> assertInstanceOf(LiteralExpression.class, predicate));
  }

  @Test
  void arithmeticIdentity() {
    List<BoundExpression> items =
        items(bind("MATCH (p:Person) RETURN p.ID + 0, p.ID * 1, p.ID * 0"));
    PropertyExpression plusZero = assertInstanceOf(PropertyExpression.class, items.get(0));
    assertEquals("+(p.ID,0)", plusZero.alias());
    PropertyExpression timesOne = assertInstanceOf(PropertyExpression.class, items.get(1));
    assertEquals("*(p.ID,1)", timesOne.alias());
    ScalarFunctionExpression timesZero =
        assertInstanceOf(ScalarFunctionExpression.class, items.get(2));
    assertEquals(ScalarImplementation.MULTIPLY, timesZero.overload().scalarImplementation());
  }

  @Test
  void foldingErrorsFailBindingWithTheNativeMessage() {
    assertEquals("Runtime exception: Divide by zero.", binderError("RETURN 1 / 0"));
    assertEquals("Runtime exception: Modulo by zero.", binderError("RETURN 1 % 0"));
    assertEquals(
        "Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.",
        binderError("RETURN 9223372036854775807 + 1"));
    assertEquals(
        "Overflow exception: Value -9223372036854775808 cannot be negated within INT64 range.",
        binderError("RETURN -(-9223372036854775807 - 1)"));
  }

  @Test
  void int64Arithmetic() {
    BoundRegularQuery query = bind("MATCH (p:Person) RETURN p.ID + 1, p.ID % 7, -p.ID");
    assertEquals(
        List.of("+(p.ID,1):INT64", "%(p.ID,7):INT64", "NEGATE(p.ID):INT64"), columns(query));
    ScalarFunctionExpression negate =
        assertInstanceOf(ScalarFunctionExpression.class, items(query).get(2));
    assertEquals(ScalarImplementation.NEGATE, negate.overload().scalarImplementation());
    assertTrue(negate.nullable());
  }

  @Test
  void foldedArithmeticTruncatesAndKeepsTheDividendSign() {
    List<BoundExpression> items = items(bind("RETURN -7 / 2, 7 / -2, -7 % 2, 7 % -2"));
    List<String> values = new ArrayList<>();
    for (BoundExpression item : items) {
      values.add(((LiteralExpression) item).value().render());
    }
    assertEquals(List.of("-3", "-3", "-1", "1"), values);
  }

  @Test
  void unimplementedOverloadsFailAfterResolution() {
    assertEquals(
        "LBJ-function-unsupported-builtin",
        unsupported("MATCH (p:Person) RETURN p.firstName + \"x\""));
    assertEquals(
        "LBJ-function-unsupported-builtin", unsupported("MATCH (p:Person) RETURN p.birthday + 1"));
    assertEquals(
        "LBJ-function-unsupported-builtin",
        unsupported("MATCH (p:Person) RETURN p.birthday - p.birthday"));
  }

  @Test
  void mismatchMessages() {
    String minus = binderError("RETURN true - 1");
    assertTrue(
        minus.startsWith(
            "Binder exception: Function - did not receive correct arguments:\n"
                + "Actual:   (BOOL,INT64)\n"
                + "Expected: (INT128,INT128) -> INT128\n"),
        minus);
    String plus = binderError("RETURN true + 1");
    assertTrue(
        plus.startsWith(
            "Binder exception: Cannot match a built-in function for given function +(BOOL,INT64)."
                + " Supported inputs are\n(INT128,INT128) -> INT128\n"),
        plus);
    assertTrue(plus.contains("(STRING,STRING) -> STRING\n"), plus);
  }

  @Test
  void arithmeticLambdaBody() {
    BoundRegularQuery query = bind("RETURN list_transform([1, 2, NULL], x -> x * 2 + 1)");
    assertEquals(
        LogicalType.list(LogicalType.INT64), query.statementResult().columns().get(0).type());
  }

  @Test
  void caseResultTypeWithANullBranch() {
    BoundRegularQuery query =
        bind("MATCH (p:Person) RETURN CASE WHEN p.ID > 1 THEN 1 ELSE NULL END");
    assertEquals(List.of("CASE WHEN GREATER_THAN(p.ID,1) THEN 1 ELSE :INT64"), columns(query));
    CaseExpression caseExpression = assertInstanceOf(CaseExpression.class, items(query).get(0));
    assertEquals(LogicalType.INT64, caseExpression.elseExpression().type());
    assertTrue(caseExpression.nullable());
  }

  @Test
  void asymmetricResultTypes() {
    assertEquals(
        "LBJ-binder-unsupported-casts",
        unsupported("MATCH (p:Person) RETURN CASE WHEN p.ID > 1 THEN 'a' ELSE 1 END"));
    assertEquals(
        "Binder exception: Expression a has data type STRING but expected INT64. Implicit cast is"
            + " not supported.",
        binderError("MATCH (p:Person) RETURN CASE WHEN p.ID > 1 THEN 1 ELSE 'a' END"));
  }

  @Test
  void simpleFormComparesWithEquals() {
    BoundRegularQuery query =
        bind("MATCH (p:Person) RETURN CASE p.ID WHEN 1 THEN 'one' WHEN 2 THEN 'two' END");
    CaseExpression caseExpression = assertInstanceOf(CaseExpression.class, items(query).get(0));
    assertEquals(2, caseExpression.alternatives().size());
    for (CaseExpression.Alternative alternative : caseExpression.alternatives()) {
      assertEquals(ExpressionType.EQUALS, alternative.when().expressionType());
      assertEquals(ExpressionType.PROPERTY, alternative.when().children().get(0).expressionType());
    }
    assertEquals(LogicalType.STRING, caseExpression.type());
    assertEquals(
        List.of("CASE WHEN EQUALS(p.ID,1) THEN oneWHEN EQUALS(p.ID,2) THEN two ELSE :STRING"),
        columns(query));
  }

  /**
   * Native binds every THEN and the ELSE once for the result type before naming the CASE, then the
   * ELSE, each WHEN and each THEN again; the literal after the CASE takes the next ID.
   */
  @Test
  void uniqueNamesFollowNativeBindingOrder() {
    List<BoundExpression> items =
        items(bind("MATCH (p:Person) RETURN CASE WHEN p.ID > 1 THEN 1 ELSE 0 END, 5"));
    CaseExpression caseExpression = assertInstanceOf(CaseExpression.class, items.get(0));
    int name = id(caseExpression);
    assertEquals("_" + name + "_CASE WHEN p.ID > 1 THEN 1 ELSE 0 END", caseExpression.uniqueName());
    assertEquals(name + 1, id(caseExpression.elseExpression()));
    CaseExpression.Alternative alternative = caseExpression.alternatives().get(0);
    assertEquals(name + 2, id(alternative.when().children().get(1)));
    assertEquals(name + 3, id(alternative.then()));
    assertEquals(name + 4, id(items.get(1)));
  }

  @Test
  void nullWhenValueMatchesNothing() {
    BoundRegularQuery query =
        bind("MATCH (p:Person) RETURN CASE p.ID WHEN NULL THEN 'n' ELSE 'e' END");
    // Native names the column after its IS_NULL(NULL) rewrite; this one renders the EQUALS.
    assertEquals(List.of("CASE WHEN EQUALS(p.ID,) THEN n ELSE e:STRING"), columns(query));
    CaseExpression caseExpression = assertInstanceOf(CaseExpression.class, items(query).get(0));
    BoundExpression when = caseExpression.alternatives().getFirst().when();
    assertEquals(ExpressionType.EQUALS, when.expressionType());
    assertEquals(LogicalTypeId.INT64, when.children().get(1).type().id());
  }

  @Test
  void searchedNullWhenIsSimplifiedAway() {
    BoundRegularQuery query = bind("MATCH (p:Person) RETURN CASE WHEN NULL THEN 'n' ELSE 'e' END");
    assertEquals(List.of("e:STRING"), columns(query));
    assertInstanceOf(LiteralExpression.class, items(query).get(0));
  }

  @Test
  void nullTestsAndCaseNullability() {
    List<BoundExpression> items =
        items(
            bind(
                "MATCH (p:Person) RETURN p.ID IS NULL, CASE WHEN p.ID > 1 THEN 1 ELSE 0 END, CASE"
                    + " WHEN p.ID > 1 THEN 1 END"));
    assertFalse(items.get(0).nullable());
    assertFalse(items.get(1).nullable());
    assertTrue(items.get(2).nullable());
    assertEquals(LogicalTypeId.INT64, items.get(1).type().id());
  }
}
