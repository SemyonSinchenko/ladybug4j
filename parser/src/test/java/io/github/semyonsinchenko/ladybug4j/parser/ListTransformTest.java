package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLambdaExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Native {@code transformListLiteral}, {@code transformListOperatorExpression}, and {@code
 * transformLambdaParameter} at {@code v0.22.1}: function names, child order, default slice
 * endpoints, raw names, and spans.
 */
class ListTransformTest {

  private static ParsedFunctionExpression function(ParsedExpression expression, String name) {
    ParsedFunctionExpression function =
        assertInstanceOf(ParsedFunctionExpression.class, expression);
    assertEquals(name, function.functionName());
    return function;
  }

  private static LiteralValue literal(ParsedExpression expression) {
    return assertInstanceOf(ParsedLiteralExpression.class, expression).value();
  }

  @Test
  void listLiteralHolesBecomeUntypedNulls() {
    String query = "RETURN [1,,3]";
    ParsedFunctionExpression list = function(Parsed.returned("[1,,3]"), "LIST_CREATION");
    assertEquals("[1,,3]", list.rawName());
    assertEquals(3, list.children().size());
    assertEquals(new LiteralValue.Int64Value(1), literal(list.children().get(0)));
    assertEquals(new LiteralValue.NullValue(), literal(list.children().get(1)));
    assertEquals("", list.children().get(1).rawName());
    assertEquals(new LiteralValue.Int64Value(3), literal(list.children().get(2)));
    assertEquals("[1,,3]", list.span().textOf(query));
  }

  @Test
  void emptyAndNestedListLiterals() {
    ParsedFunctionExpression empty = function(Parsed.returned("[]"), "LIST_CREATION");
    assertTrue(empty.children().isEmpty());
    assertEquals("[]", empty.rawName());
    ParsedFunctionExpression nested = function(Parsed.returned("[[1], [ 2 ]]"), "LIST_CREATION");
    assertEquals("[[1], [ 2 ]]", nested.rawName());
    assertEquals("[ 2 ]", function(nested.children().get(1), "LIST_CREATION").rawName());
  }

  @Test
  void inReversesItsOperands() {
    String query = "RETURN 2 IN [1,2]";
    ParsedFunctionExpression contains = function(Parsed.returned("2 IN [1,2]"), "LIST_CONTAINS");
    function(contains.children().get(0), "LIST_CREATION");
    assertEquals(new LiteralValue.Int64Value(2), literal(contains.children().get(1)));
    assertEquals("2 IN [1,2]", contains.rawName());
    assertEquals("2 IN [1,2]", contains.span().textOf(query));
  }

  @Test
  void extractTakesTheListThenTheIndex() {
    String query = "RETURN [1,2][-1]";
    ParsedFunctionExpression extract = function(Parsed.returned("[1,2][-1]"), "LIST_EXTRACT");
    function(extract.children().get(0), "LIST_CREATION");
    assertEquals(new LiteralValue.Int64Value(-1), literal(extract.children().get(1)));
    assertEquals("[1,2][-1]", extract.rawName());
    assertEquals("[1,2][-1]", extract.span().textOf(query));
  }

  @Test
  void slicesFillMissingEndpointsWithInt32Literals() {
    assertSlice("[1,2][:]", new LiteralValue.Int32Value(1), new LiteralValue.Int32Value(-1));
    assertSlice("[1,2][..]", new LiteralValue.Int32Value(1), new LiteralValue.Int32Value(-1));
    assertSlice("[1,2][2:]", new LiteralValue.Int64Value(2), new LiteralValue.Int32Value(-1));
    assertSlice("[1,2][:2]", new LiteralValue.Int32Value(1), new LiteralValue.Int64Value(2));
    assertSlice("[1,2][1..2]", new LiteralValue.Int64Value(1), new LiteralValue.Int64Value(2));
    ParsedFunctionExpression slice = function(Parsed.returned("[1,2][:]"), "LIST_SLICE");
    assertEquals("1", slice.children().get(1).rawName());
    assertEquals("-1", slice.children().get(2).rawName());
  }

  private static void assertSlice(String text, LiteralValue begin, LiteralValue end) {
    ParsedFunctionExpression slice = function(Parsed.returned(text), "LIST_SLICE");
    assertEquals(text, slice.rawName());
    function(slice.children().get(0), "LIST_CREATION");
    assertEquals(begin, literal(slice.children().get(1)));
    assertEquals(end, literal(slice.children().get(2)));
  }

  /**
   * openCypher binds postfix indexing and slicing tighter than IN, so they apply to IN's list;
   * native applies them to the result of IN and slices a boolean.
   */
  @Test
  void indexingAndSlicingBindTighterThanIn() {
    String query = "RETURN 2 IN [1,2][1..2]";
    ParsedFunctionExpression contains =
        function(Parsed.returned("2 IN [1,2][1..2]"), "LIST_CONTAINS");
    ParsedFunctionExpression slice = function(contains.children().get(0), "LIST_SLICE");
    assertEquals("[1,2][1..2]", slice.rawName());
    function(slice.children().get(0), "LIST_CREATION");
    assertEquals(new LiteralValue.Int64Value(2), literal(contains.children().get(1)));
    assertEquals("2 IN [1,2][1..2]", contains.rawName());
    assertEquals("2 IN [1,2][1..2]", contains.span().textOf(query));

    ParsedFunctionExpression outer =
        function(Parsed.returned("2 IN [[1],[2]][2] IN [true]"), "LIST_CONTAINS");
    ParsedFunctionExpression inner = function(outer.children().get(1), "LIST_CONTAINS");
    function(inner.children().get(0), "LIST_EXTRACT");
    function(outer.children().get(0), "LIST_CREATION");
  }

  @Test
  void listOperatorsChainLeftToRight() {
    ParsedFunctionExpression outer = function(Parsed.returned("[[1]][1][1]"), "LIST_EXTRACT");
    ParsedFunctionExpression inner = function(outer.children().get(0), "LIST_EXTRACT");
    assertEquals("[[1]][1]", inner.rawName());
    assertEquals("[[1]][1][1]", outer.rawName());
  }

  @Test
  void lambdaArgumentsKeepVariablesAndBody() {
    String query = "RETURN list_filter([1,2], x -> x > 1)";
    ParsedFunctionExpression filter =
        function(Parsed.returned("list_filter([1,2], x -> x > 1)"), "list_filter");
    ParsedLambdaExpression lambda =
        assertInstanceOf(ParsedLambdaExpression.class, filter.children().get(1));
    assertEquals(ExpressionType.LAMBDA, lambda.type());
    assertEquals(List.of("x"), lambda.variableNames());
    assertTrue(lambda.children().isEmpty());
    assertEquals(ExpressionType.GREATER_THAN, lambda.body().type());
    assertInstanceOf(ParsedVariableExpression.class, lambda.body().children().get(0));
    assertEquals("x -> x > 1", lambda.rawName());
    assertEquals("x -> x > 1", lambda.span().textOf(query));
    ParsedLambdaExpression pair =
        assertInstanceOf(
            ParsedLambdaExpression.class,
            function(Parsed.returned("list_transform([1], (x, `y`) -> y)"), "list_transform")
                .children()
                .get(1));
    assertEquals(List.of("x", "y"), pair.variableNames());
  }

  @Test
  void bracketComprehensionIsAListOfABitwiseOr() {
    // Native parses [x IN [1,2] | x] as a one-element list of (x IN [1,2]) | x.
    assertEquals("x IN [1,2] | x", Parsed.returned("[x IN [1,2] | x]").children().get(0).rawName());
  }
}
