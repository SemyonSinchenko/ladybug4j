package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.CaseExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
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
            TestSchemas.benchmark(),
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

  /**
   * Beyond native: a simplification that would drop an aggregate keeps the expression, so the
   * projection still aggregates; native {@code v0.22.1} drops it.
   */
  @Test
  void simplificationKeepsAnAggregate() {
    BoundRegularQuery query =
        bind(
            "MATCH (p:Person) RETURN CASE WHEN true THEN 0 ELSE count(*) END,"
                + " CASE WHEN false THEN count(*) ELSE 1 END, false AND count(*) > 0,"
                + " true OR count(*) > 0, count(*) > 0 AND false");
    List<BoundExpression> items = items(query);
    assertInstanceOf(CaseExpression.class, items.get(0));
    assertInstanceOf(CaseExpression.class, items.get(1));
    assertEquals(ExpressionType.AND, items.get(2).expressionType());
    assertEquals(ExpressionType.OR, items.get(3).expressionType());
    assertEquals(ExpressionType.AND, items.get(4).expressionType());
    assertEquals(
        List.of(
            "CASE WHEN True THEN 0 ELSE COUNT_STAR():INT64",
            "CASE WHEN False THEN COUNT_STAR() ELSE 1:INT64",
            "AND(False,GREATER_THAN(COUNT_STAR(),0)):BOOL",
            "OR(True,GREATER_THAN(COUNT_STAR(),0)):BOOL",
            "AND(GREATER_THAN(COUNT_STAR(),0),False):BOOL"),
        columns(query));
    BoundRegularQuery grouped =
        bind("MATCH (p:Person) RETURN p.gender, CASE WHEN true THEN 1 ELSE count(*) END AS v");
    var body = grouped.singleQueries().get(0).queryParts().get(0).projectionBody();
    assertEquals(1, body.aggregateExpressions().size());
    assertEquals(
        List.of("p.gender"),
        body.groupByExpressions().stream().map(BoundExpression::render).toList());
    // Neutral literals still go, and an aggregate the CASE keeps in its result stays simplified.
    assertEquals(
        List.of(
            "GREATER_THAN(COUNT_STAR(),0):BOOL",
            "COUNT_STAR():INT64",
            "CASE WHEN GREATER_THAN(p.ID,1) THEN COUNT_STAR() ELSE 0:INT64"),
        columns(
            bind(
                "MATCH (p:Person) RETURN true AND count(*) > 0, CASE WHEN true THEN count(*) ELSE"
                    + " 0 END, CASE WHEN false THEN 1 WHEN p.ID > 1 THEN count(*) ELSE 0 END")));
    // An aggregate computed by an earlier clause is a scope expression, not this clause's
    // aggregate, so the simplification drops it as native does.
    List<BoundExpression> scoped =
        bind("MATCH (p:Person) WITH count(*) AS c RETURN CASE WHEN true THEN 0 ELSE c END,"
                + " false AND c > 0")
            .singleQueries()
            .get(0)
            .queryParts()
            .get(1)
            .projectionBody()
            .projectionExpressions();
    assertInstanceOf(LiteralExpression.class, scoped.get(0));
    assertInstanceOf(LiteralExpression.class, scoped.get(1));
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
  void aFoldingErrorInAnOperandTheSimplificationDropsIsNeverRaised() {
    List<BoundExpression> items =
        items(
            bind(
                "RETURN true OR 1 / 0 > 0, false AND 1 % 0 = 1,"
                    + " CASE WHEN true OR 1 / 0 > 0 THEN 1 ELSE 2 END,"
                    + " CASE WHEN true THEN 1 ELSE 1 / 0 END, NOT (false AND 1 / 0 > 0),"
                    + " true OR (false AND 1 / 0 > 0) OR 1 / 0 > 0"));
    List<String> values = new ArrayList<>();
    for (BoundExpression item : items) {
      values.add(assertInstanceOf(LiteralExpression.class, item).value().render());
    }
    assertEquals(List.of("True", "False", "1", "1", "True", "True"), values);
  }

  @Test
  void aFoldingErrorInAnOperandThatStaysStillFailsBinding() {
    for (String query :
        List.of(
            "RETURN false OR 1 / 0 > 0",
            "RETURN NULL OR 1 / 0 > 0",
            "RETURN true AND (false OR 1 / 0 > 0)",
            "RETURN CASE WHEN false THEN 1 ELSE 1 / 0 END",
            "RETURN CASE WHEN 1 / 0 > 0 THEN 1 ELSE 2 END",
            "MATCH (p:Person) RETURN p.ID > 0 OR 1 / 0 > 0")) {
      assertEquals("Runtime exception: Divide by zero.", binderError(query), query);
    }
  }

  @Test
  void aNullTestOrItsComplementOverAPlainReadIsTrue() {
    BoundRegularQuery query =
        bind(
            "MATCH (p:Person) RETURN p.ID IS NULL OR p.ID IS NOT NULL,"
                + " p IS NOT NULL OR p IS NULL, p.ID IS NULL OR p.firstName IS NOT NULL,"
                + " p.ID IS NULL AND p.ID IS NOT NULL,"
                + " (p.ID + 1) IS NULL OR (p.ID + 1) IS NOT NULL");
    List<BoundExpression> items = items(query);
    for (int i = 0; i < 2; i++) {
      LiteralExpression literal = assertInstanceOf(LiteralExpression.class, items.get(i));
      assertEquals("True", literal.value().render());
    }
    for (int i = 2; i < items.size(); i++) {
      assertInstanceOf(ScalarFunctionExpression.class, items.get(i), "not folded: " + i);
    }
    // The column keeps the name of the expression it replaced.
    assertEquals(
        "OR(IS_NULL(p.ID),IS_NOT_NULL(p.ID)):BOOL",
        columns(bind("MATCH (p:Person) RETURN p.ID IS NULL OR p.ID IS NOT NULL")).getFirst());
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

  /** Native's string {@code +} resolves to the concatenation and keeps its {@code +} name. */
  @Test
  void stringPlusResolvesToTheConcatenation() {
    assertEquals(
        List.of("+(p.firstName,x):STRING"),
        columns(bind("MATCH (p:Person) RETURN p.firstName + \"x\"")));
  }

  @Test
  void dateDifferenceResolvesNativesOverloadAndIsImplemented() {
    ScalarFunctionExpression difference =
        (ScalarFunctionExpression)
            items(bind("MATCH (p:Person) RETURN p.birthday - p.birthday")).getFirst();
    assertEquals(LogicalType.of(LogicalTypeId.INT64), difference.type());
    assertEquals(ScalarImplementation.DATE_DIFF, difference.overload().scalarImplementation());
    assertTrue(difference.overload().isImplemented());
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
    // An integer ELSE after a STRING THEN is cast to STRING at run time, as native does.
    assertEquals(
        List.of("CASE WHEN GREATER_THAN(p.ID,1) THEN a ELSE CAST(1, STRING):STRING"),
        columns(bind("MATCH (p:Person) RETURN CASE WHEN p.ID > 1 THEN 'a' ELSE 1 END")));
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
