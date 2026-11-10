package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedCaseExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Native arithmetic, unary minus and CASE shapes, raw names and spans. */
class ArithmeticAndCaseTransformTest {

  private static ParsedFunctionExpression function(ParsedExpression expression, String name) {
    ParsedFunctionExpression function =
        assertInstanceOf(ParsedFunctionExpression.class, expression);
    assertEquals(name, function.functionName());
    assertFalse(function.distinct());
    return function;
  }

  @Test
  void additionAndSubtractionAreLeftDeep() {
    ParsedFunctionExpression root = function(Parsed.returned("a.x + 1 - a.y"), "-");
    ParsedFunctionExpression left = function(root.children().get(0), "+");
    assertEquals(ExpressionType.PROPERTY, left.children().get(0).type());
    assertEquals(ExpressionType.LITERAL, left.children().get(1).type());
    assertEquals(ExpressionType.PROPERTY, root.children().get(1).type());
    assertEquals("a.x + 1 - a.y", root.rawName());
    assertEquals("a.x + 1", left.rawName());
  }

  @Test
  void multiplicationBindsTighter() {
    ParsedFunctionExpression root = function(Parsed.returned("a.x + a.y * 2 % 3"), "+");
    ParsedFunctionExpression modulo = function(root.children().get(1), "%");
    ParsedFunctionExpression multiply = function(modulo.children().get(0), "*");
    assertEquals("a.y * 2", multiply.rawName());
    assertEquals(ExpressionType.LITERAL, modulo.children().get(1).type());
  }

  @Test
  void powerIsAFunctionNamedCaret() {
    ParsedFunctionExpression power = function(Parsed.returned("a.x ^ 2"), "^");
    assertEquals(2, power.children().size());
    assertEquals("a.x ^ 2", power.rawName());
  }

  @Test
  void rawNamesNormalizeOperatorSpacing() {
    assertEquals("a.x + 1", Parsed.returned("a.x+1").rawName());
    assertEquals("a.x / 2", Parsed.returned("a.x  /  2").rawName());
  }

  @Test
  void minusSignsWrapNegateUnlessTheOperandIsANumberLiteral() {
    String query = "RETURN - - a.x, -a.x, -5, - -5";
    List<ParsedExpression> items =
        Parsed.projection(Parsed.single(query)).items().stream()
            .map(item -> item.expression().orElseThrow())
            .toList();
    ParsedFunctionExpression outer = function(items.get(0), "NEGATE");
    ParsedFunctionExpression inner = function(outer.children().get(0), "NEGATE");
    assertEquals(ExpressionType.PROPERTY, inner.children().get(0).type());
    assertEquals("--a.x", outer.rawName());
    assertEquals("-a.x", inner.rawName());
    assertEquals("- - a.x", outer.span().textOf(query));
    assertEquals("- a.x", inner.span().textOf(query));
    assertEquals("-a.x", function(items.get(1), "NEGATE").rawName());
    assertEquals(
        new LiteralValue.Int64Value(-5),
        assertInstanceOf(ParsedLiteralExpression.class, items.get(2)).value());
    assertEquals(
        new LiteralValue.Int64Value(5),
        assertInstanceOf(ParsedLiteralExpression.class, items.get(3)).value());
  }

  @Test
  void factorialStaysUnsupported() {
    String query = "MATCH (a) RETURN -a.x!";
    UnsupportedSyntaxException failure =
        assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(query));
    assertEquals(UnsupportedSyntax.UNARY_OPERATOR, failure.feature());
    // The factorial applies before the NEGATE, so the minus sign is outside its span.
    assertEquals("a.x!", failure.span().textOf(query));
    // A minus sign folded into a number literal belongs to the factorial's operand.
    String literal = "RETURN -5!";
    UnsupportedSyntaxException literalFailure =
        assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(literal));
    assertEquals("-5!", literalFailure.span().textOf(literal));
  }

  @Test
  void searchedCase() {
    String query = "RETURN CASE WHEN a.x > 1 THEN 'big' ELSE 'small' END";
    ParsedCaseExpression parsed =
        assertInstanceOf(
            ParsedCaseExpression.class,
            Parsed.projection(Parsed.single(query)).items().get(0).expression().orElseThrow());
    assertEquals(ExpressionType.CASE_ELSE, parsed.type());
    assertTrue(parsed.caseOperand().isEmpty());
    assertEquals(1, parsed.alternatives().size());
    assertEquals(ExpressionType.GREATER_THAN, parsed.alternatives().get(0).when().type());
    assertTrue(parsed.elseExpression().isPresent());
    assertEquals("CASE WHEN a.x > 1 THEN 'big' ELSE 'small' END", parsed.span().textOf(query));
    assertEquals(3, parsed.children().size());
  }

  @Test
  void simpleCaseKeepsAlternativesInSourceOrder() {
    ParsedCaseExpression parsed =
        assertInstanceOf(
            ParsedCaseExpression.class,
            Parsed.returned("CASE a.x WHEN 1 THEN 'one' WHEN 2 THEN 'two' END"));
    assertEquals(ExpressionType.PROPERTY, parsed.caseOperand().orElseThrow().type());
    assertEquals(2, parsed.alternatives().size());
    assertEquals("1", parsed.alternatives().get(0).when().rawName());
    assertEquals("2", parsed.alternatives().get(1).when().rawName());
    assertTrue(parsed.elseExpression().isEmpty());
    assertEquals(
        List.of("a.x", "1", "'one'", "2", "'two'"),
        parsed.children().stream().map(ParsedExpression::rawName).toList());
  }

  @Test
  void simpleCaseWithElse() {
    ParsedCaseExpression parsed =
        assertInstanceOf(
            ParsedCaseExpression.class, Parsed.returned("CASE a.x WHEN 1 THEN 2 ELSE 3 END"));
    assertEquals("a.x", parsed.caseOperand().orElseThrow().rawName());
    assertEquals("3", parsed.elseExpression().orElseThrow().rawName());
  }

  @Test
  void caseRawNameIsTheTextWithWhitespace() {
    assertEquals(
        "CASE  WHEN a.x > 1 THEN 1 END",
        Parsed.returned("CASE  WHEN a.x > 1 THEN 1 END").rawName());
  }

  @Test
  void caseReportsTheFirstUnsupportedConstructInSourceOrder() {
    String query = "RETURN CASE WHEN a.x THEN 1! ELSE $p END";
    UnsupportedSyntaxException failure =
        assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(query));
    assertEquals(UnsupportedSyntax.UNARY_OPERATOR, failure.feature());
  }
}
