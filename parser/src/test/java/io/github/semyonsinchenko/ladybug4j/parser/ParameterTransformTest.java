package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedParameterExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@code $name} atoms, transformed as native {@code transformParameterExpression} does. */
class ParameterTransformTest {

  private static ParsedParameterExpression parameter(ParsedExpression expression) {
    return assertInstanceOf(ParsedParameterExpression.class, expression);
  }

  private static RegularQuery query(String text) {
    List<Statement> statements = Parser.parseQuery(text);
    assertEquals(1, statements.size());
    return (RegularQuery) statements.get(0);
  }

  @Test
  void namedParameter() {
    String text = "MATCH (a:Person) WHERE a.ID = $id RETURN a.ID";
    ParsedParameterExpression id = parameter(Parsed.where(text).children().get(1));
    assertEquals("id", id.name());
    assertEquals("$id", id.rawName());
    assertEquals("$id", id.span().textOf(text));
    assertEquals(ExpressionType.PARAMETER, id.type());
    assertEquals(List.of(), id.children());
    assertEquals(List.of("id"), query(text).parameterNames());
  }

  @Test
  void numberedParameter() {
    ParsedParameterExpression one = parameter(Parsed.returned("$1 + 1").children().get(0));
    assertEquals("1", one.name());
    assertEquals("$1", one.rawName());
  }

  @Test
  void backquotedNameKeepsItsQuotes() {
    ParsedParameterExpression quoted = parameter(Parsed.returned("$`my p`"));
    assertEquals("`my p`", quoted.name());
    assertEquals("$`my p`", quoted.rawName());
  }

  @Test
  void parameterInAPropertyMap() {
    String text = "MATCH (p:Person {ID: $id}) RETURN p.ID";
    var properties =
        Parsed.match(Parsed.single(text)).patternElements().get(0).firstNode().properties();
    assertEquals("ID", properties.get(0).key());
    assertEquals("id", parameter(properties.get(0).value()).name());
  }

  @Test
  void parameterAsAWholePropertyMapIsASyntaxError() {
    assertThrows(ParserException.class, () -> Parser.parseQuery("MATCH (n $param) RETURN n"));
  }

  @Test
  void parameterNamesAreInSourceOrderOfFirstOccurrence() {
    assertEquals(List.of("b", "a"), query("RETURN $b, $a, $b").parameterNames());
    assertEquals(
        List.of("min", "id", "n"),
        query(
                "MATCH (a:Person) WHERE a.ID > $min AND EXISTS { MATCH (a)-[:knows]->(b)"
                    + " WHERE b.ID = $id } WITH a RETURN a.ID ORDER BY a.ID LIMIT $n")
            .parameterNames());
    assertEquals(List.of(), query("RETURN 1").parameterNames());
  }

  @Test
  void eachStatementHasItsOwnParameterNames() {
    List<Statement> statements = Parser.parseQuery("RETURN $a; RETURN $b;");
    assertEquals(List.of("a"), ((RegularQuery) statements.get(0)).parameterNames());
    assertEquals(List.of("b"), ((RegularQuery) statements.get(1)).parameterNames());
  }
}
