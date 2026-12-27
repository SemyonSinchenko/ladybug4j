package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedOperatorExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.NodePattern;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** AST records copy their inputs and expose unmodifiable child lists. */
class AstImmutabilityTest {

  private static final SourceSpan SPAN = new SourceSpan(0, 1, 1, 0);

  @Test
  void recordsDefensivelyCopyTheirLists() {
    ParsedExpression one = new ParsedLiteralExpression(new LiteralValue.Int64Value(1), "1", SPAN);
    List<ParsedExpression> children = new ArrayList<>(List.of(one));
    ParsedFunctionExpression function =
        new ParsedFunctionExpression("f", false, children, "f(1)", SPAN);
    children.add(one);
    assertEquals(1, function.children().size());

    List<String> labels = new ArrayList<>(List.of("Person"));
    NodePattern node = new NodePattern(Optional.empty(), labels, List.of(), SPAN);
    labels.clear();
    assertEquals(List.of("Person"), node.tableNames());
  }

  @Test
  void parsedChildListsAreUnmodifiable() {
    SingleQuery query = Parsed.benchmark(7);
    MatchClause match = Parsed.match(query);
    assertThrows(UnsupportedOperationException.class, () -> query.readingClauses().clear());
    assertThrows(UnsupportedOperationException.class, () -> match.patternElements().clear());
    assertThrows(
        UnsupportedOperationException.class, () -> match.patternElements().get(0).chains().clear());
    assertThrows(
        UnsupportedOperationException.class,
        () -> match.patternElements().get(0).firstNode().properties().clear());
    assertThrows(
        UnsupportedOperationException.class, () -> match.where().orElseThrow().children().clear());
    assertThrows(
        UnsupportedOperationException.class,
        () -> query.returnClause().projectionBody().items().clear());
  }

  @Test
  void operatorArityIsChecked() {
    ParsedExpression one = new ParsedLiteralExpression(new LiteralValue.Int64Value(1), "1", SPAN);
    assertThrows(
        IllegalArgumentException.class,
        () -> new ParsedOperatorExpression(ExpressionType.AND, List.of(one), "1", SPAN));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ParsedOperatorExpression(ExpressionType.FUNCTION, List.of(one), "1", SPAN));
  }

  @Test
  void literalRangesAreChecked() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new LiteralValue.Int128Value(LiteralValue.INT128_MAX.add(java.math.BigInteger.ONE)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LiteralValue.Uint128Value(java.math.BigInteger.ONE.negate()));
  }
}
