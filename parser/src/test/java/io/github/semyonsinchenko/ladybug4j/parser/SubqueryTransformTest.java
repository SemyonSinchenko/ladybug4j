package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedOperatorExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedSubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.SubqueryType;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElement;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionItem;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@code EXISTS}/{@code COUNT} subqueries and pattern expressions, transformed as native {@code
 * transformExistCountSubquery} and {@code transformPathPattern} do.
 */
class SubqueryTransformTest {

  private static ParsedSubqueryExpression subquery(ParsedExpression expression) {
    return assertInstanceOf(ParsedSubqueryExpression.class, expression);
  }

  private static UnsupportedSyntaxException reject(String query) {
    return assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(query));
  }

  @Test
  void existsSubqueryInAWhere() {
    String query =
        "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 } RETURN"
            + " a.ID";
    ParsedSubqueryExpression exists = subquery(Parsed.where(query));
    assertEquals(SubqueryType.EXISTS, exists.subqueryType());
    assertEquals(ExpressionType.SUBQUERY, exists.type());
    assertEquals(1, exists.patternElements().size());
    PatternElement element = exists.patternElements().get(0);
    assertEquals("a", element.firstNode().variable().orElseThrow());
    assertEquals("b", element.chains().get(0).node().variable().orElseThrow());
    assertEquals("b.ID > 3", exists.where().orElseThrow().rawName());
    assertTrue(exists.children().isEmpty(), "the WHERE is not an ordinary child");
    assertEquals(
        "EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 }", exists.span().textOf(query));
    // Native ctx.getText() keeps the SP tokens.
    assertEquals("EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 }", exists.rawName());
  }

  @Test
  void countSubqueryInAProjection() {
    String query = "MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n";
    ProjectionItem item = Parsed.projection(Parsed.single(query)).items().get(1);
    assertEquals("n", item.alias().orElseThrow());
    ParsedSubqueryExpression count = subquery(item.requireExpression());
    assertEquals(SubqueryType.COUNT, count.subqueryType());
    assertTrue(count.where().isEmpty());
    assertEquals("COUNT { MATCH (a)-[:knows]->(b:Person) }", count.rawName());
  }

  @Test
  void severalPatternPartsKeepSourceOrder() {
    ParsedSubqueryExpression exists =
        subquery(
            Parsed.where(
                "MATCH (a:Person) WHERE EXISTS {MATCH (a)-[:knows]->(b), (b)-[:knows]->(c:Person)}"
                    + " RETURN a.ID"));
    List<PatternElement> elements = exists.patternElements();
    assertEquals(2, elements.size());
    assertEquals("a", elements.get(0).firstNode().variable().orElseThrow());
    assertEquals("b", elements.get(1).firstNode().variable().orElseThrow());
  }

  @Test
  void nestedSubqueryIsInsideTheOuterWhere() {
    ParsedSubqueryExpression outer =
        subquery(
            Parsed.where(
                "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b) WHERE EXISTS { MATCH"
                    + " (b)-[:knows]->(c) } } RETURN a.ID"));
    ParsedSubqueryExpression inner = subquery(outer.where().orElseThrow());
    assertEquals(SubqueryType.EXISTS, inner.subqueryType());
    assertEquals("b", inner.patternElements().get(0).firstNode().variable().orElseThrow());
  }

  @Test
  void shortFormIsASyntaxError() {
    assertThrows(
        ParserException.class,
        () -> Parser.parseQuery("MATCH (a:Person) WHERE EXISTS { (a)-[:knows]->(b) } RETURN a.ID"));
  }

  @Test
  void joinHintInsideASubqueryIsRejected() {
    String query =
        "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[e:knows]->(b) HINT a JOIN (e JOIN b) }"
            + " RETURN a.ID";
    UnsupportedSyntaxException failure = reject(query);
    assertEquals(UnsupportedSyntax.JOIN_HINT, failure.feature());
    assertEquals("HINT a JOIN (e JOIN b)", failure.span().textOf(query));
  }

  @Test
  void negatedPatternExpression() {
    String query = "MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN a.ID";
    ParsedOperatorExpression not =
        assertInstanceOf(ParsedOperatorExpression.class, Parsed.where(query));
    assertEquals(ExpressionType.NOT, not.type());
    ParsedSubqueryExpression exists = subquery(not.children().get(0));
    assertEquals(SubqueryType.EXISTS, exists.subqueryType());
    assertTrue(exists.where().isEmpty());
    assertEquals("(b)-[:knows]->(a)", exists.rawName());
    assertEquals("(b)-[:knows]->(a)", exists.span().textOf(query));
    PatternElement element = exists.patternElements().get(0);
    assertTrue(element.pathName().isEmpty());
    assertEquals("b", element.firstNode().variable().orElseThrow());
    assertEquals("a", element.chains().get(0).node().variable().orElseThrow());
  }

  @Test
  void plainPatternExpressionWithAnAnonymousEndNode() {
    ParsedSubqueryExpression exists =
        subquery(Parsed.where("MATCH (a:Person) WHERE (a)-[:knows]->() RETURN a.ID"));
    assertEquals(SubqueryType.EXISTS, exists.subqueryType());
    assertTrue(exists.patternElements().get(0).chains().get(0).node().variable().isEmpty());
  }

  @Test
  void unsupportedContentInsideASubqueryIsStillRejected() {
    assertEquals(
        UnsupportedSyntax.BITWISE_OPERATOR,
        reject("MATCH (a) WHERE EXISTS { MATCH (a)-[:knows]->(b) WHERE b.x & 1 = 0 } RETURN a")
            .feature());
    assertEquals(
        UnsupportedSyntax.RECURSIVE_RELATIONSHIP,
        reject("MATCH (a) WHERE EXISTS { MATCH (a)-[:knows* SHORTEST 1..2]->(b) } RETURN a")
            .feature());
  }
}
