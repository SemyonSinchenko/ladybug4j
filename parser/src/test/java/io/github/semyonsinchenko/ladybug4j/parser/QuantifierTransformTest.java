package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLambdaExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedOperatorExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedPropertyExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionItem;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Native {@code transformOcQuantifier} at {@code v0.22.1}: a quantifier becomes a function call
 * over the list and a one-variable lambda {@code x->predicate}.
 */
class QuantifierTransformTest {

  @Test
  void quantifierShapes() {
    String query =
        "RETURN all(x IN [1,2] WHERE x > 0), any(x IN [1] WHERE x = 1), none(x IN [] WHERE x = 1),"
            + " single(x IN [1,2] WHERE x = 2)";
    List<ProjectionItem> items = Parsed.projection(Parsed.single(query)).items();
    String[] names = {"ALL", "ANY", "NONE", "SINGLE"};
    String[] lambdas = {"x->x > 0", "x->x = 1", "x->x = 1", "x->x = 2"};
    String[] raw = {
      "all(x IN [1,2] WHERE x > 0)",
      "any(x IN [1] WHERE x = 1)",
      "none(x IN [] WHERE x = 1)",
      "single(x IN [1,2] WHERE x = 2)"
    };
    for (int i = 0; i < 4; i++) {
      ParsedFunctionExpression function =
          assertInstanceOf(ParsedFunctionExpression.class, items.get(i).requireExpression());
      assertEquals(names[i], function.functionName());
      assertEquals(raw[i], function.rawName());
      assertEquals(raw[i], function.span().textOf(query));
      assertEquals(2, function.children().size());
      assertEquals(
          "LIST_CREATION",
          assertInstanceOf(ParsedFunctionExpression.class, function.children().get(0))
              .functionName());
      ParsedLambdaExpression lambda =
          assertInstanceOf(ParsedLambdaExpression.class, function.children().get(1));
      assertEquals(List.of("x"), lambda.variableNames());
      assertEquals(lambdas[i], lambda.rawName());
      assertTrue(lambda.children().isEmpty());
    }
  }

  @Test
  void quantifierOverAPathFunction() {
    ParsedExpression where =
        Parsed.where("MATCH p = (a)-[:R*1..2]->(b) WHERE all(r IN rels(p) WHERE r.w > 1) RETURN b");
    ParsedFunctionExpression all = assertInstanceOf(ParsedFunctionExpression.class, where);
    assertEquals("ALL", all.functionName());
    ParsedFunctionExpression rels =
        assertInstanceOf(ParsedFunctionExpression.class, all.children().get(0));
    assertEquals("rels", rels.functionName());
    assertInstanceOf(ParsedVariableExpression.class, rels.children().get(0));
    ParsedLambdaExpression lambda =
        assertInstanceOf(ParsedLambdaExpression.class, all.children().get(1));
    assertEquals(List.of("r"), lambda.variableNames());
    assertEquals("r->r.w > 1", lambda.rawName());
    ParsedOperatorExpression greater =
        assertInstanceOf(ParsedOperatorExpression.class, lambda.body());
    assertInstanceOf(ParsedPropertyExpression.class, greater.children().get(0));
  }

  @Test
  void quantifierWithoutWhereIsASyntaxError() {
    ParserException failure =
        assertThrows(ParserException.class, () -> Parser.parseQuery("RETURN all(x IN [1,2])"));
    assertTrue(
        failure.getMessage().startsWith("Parser exception: Invalid input"), failure.getMessage());
  }
}
