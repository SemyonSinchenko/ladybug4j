package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedPropertyExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Native expression shapes, precedence, associativity, and raw names. */
class ExpressionTransformTest {

  private static ParsedExpression child(ParsedExpression expression, int index) {
    return expression.children().get(index);
  }

  @Test
  void andBindsTighterThanOr() {
    ParsedExpression where =
        Parsed.where("MATCH (a) WHERE a.x = 1 OR a.y = 2 AND a.z = 3 RETURN a");
    assertEquals(ExpressionType.OR, where.type());
    assertEquals(ExpressionType.EQUALS, child(where, 0).type());
    assertEquals(ExpressionType.AND, child(where, 1).type());
    assertEquals("a.x = 1 OR a.y = 2 AND a.z = 3", where.rawName());
  }

  @Test
  void precedenceFromOrDownToNot() {
    ParsedExpression where =
        Parsed.where("MATCH (a) WHERE NOT a.x = 1 OR a.y = 2 XOR a.z = 3 AND a.w = 4 RETURN a");
    assertEquals(ExpressionType.OR, where.type());
    assertEquals(ExpressionType.NOT, child(where, 0).type());
    assertEquals("NOT a.x = 1", child(where, 0).rawName());
    ParsedExpression xor = child(where, 1);
    assertEquals(ExpressionType.XOR, xor.type());
    assertEquals(ExpressionType.AND, child(xor, 1).type());
  }

  @Test
  void conjunctionsAreLeftDeep() {
    ParsedExpression where = Parsed.match(Parsed.benchmark(4)).where().orElseThrow();
    assertEquals(ExpressionType.AND, where.type());
    ParsedExpression left = child(where, 0);
    assertEquals(ExpressionType.AND, left.type());
    assertEquals("p.firstName = \"Alfredo\" AND p.lastName = \"Gomez\"", left.rawName());
    assertEquals(ExpressionType.GREATER_THAN, child(where, 1).type());
    assertEquals(
        "p.firstName = \"Alfredo\" AND p.lastName = \"Gomez\" AND c.length > 100", where.rawName());
    ParsedExpression chain = Parsed.where("MATCH (a) WHERE a.x OR a.y OR a.z RETURN a");
    assertEquals(ExpressionType.OR, child(chain, 0).type());
    assertEquals("a.x OR a.y", child(chain, 0).rawName());
    assertEquals(ExpressionType.PROPERTY, child(child(chain, 0), 0).type());
  }

  @Test
  void repeatedNotWrapsOncePerKeyword() {
    ParsedExpression where = Parsed.where("MATCH (a) WHERE NOT NOT a.x = 1 RETURN a");
    assertEquals(ExpressionType.NOT, where.type());
    assertEquals(ExpressionType.NOT, child(where, 0).type());
    assertEquals("NOT NOT a.x = 1", where.rawName());
    assertEquals("NOT a.x = 1", child(where, 0).rawName());
  }

  @Test
  void sixComparisonsKeepTheirSourceTextAsRawName() {
    String query =
        "MATCH (a) WHERE a.x>=1 AND a.y <= 2 AND a.z<3 AND a.w >4 AND a.v<>5 AND a.u   =   6"
            + " RETURN a";
    ParsedExpression where = Parsed.where(query);
    List<ExpressionType> types =
        List.of(
            ExpressionType.GREATER_THAN_EQUALS,
            ExpressionType.LESS_THAN_EQUALS,
            ExpressionType.LESS_THAN,
            ExpressionType.GREATER_THAN,
            ExpressionType.NOT_EQUALS,
            ExpressionType.EQUALS);
    List<String> raws = List.of("a.x>=1", "a.y <= 2", "a.z<3", "a.w >4", "a.v<>5", "a.u   =   6");
    ParsedExpression node = where;
    for (int i = types.size() - 1; i >= 0; i--) {
      ParsedExpression comparison = i == 0 ? node : child(node, 1);
      assertEquals(types.get(i), comparison.type());
      assertEquals(raws.get(i), comparison.rawName());
      assertEquals(2, comparison.children().size());
      node = i == 0 ? node : child(node, 0);
    }
  }

  @Test
  void commentsInsideAComparisonBecomePartOfItsRawName() {
    assertEquals(
        "a.x /* c */ = 1", Parsed.where("MATCH (a) WHERE a.x /* c */ = 1 RETURN a").rawName());
  }

  @Test
  void nonBinaryComparisonFailsWithTheNativeDiagnostic() {
    ParserException failure =
        assertThrows(
            ParserException.class,
            () -> Parser.parseQuery("MATCH (a) WHERE a.x = b.y = c.z RETURN a"));
    assertTrue(
        failure.body().startsWith("Non-binary comparison (e.g. a=b=c) is not supported"),
        failure.getMessage());
    assertEquals(16, failure.offset());
  }

  @Test
  void containsIsANativeFunctionWithPropertyAndLiteralChildren() {
    ParsedExpression contains =
        Parsed.where("MATCH (post) WHERE post.content CONTAINS \"Zulu\" RETURN post");
    ParsedFunctionExpression function = (ParsedFunctionExpression) contains;
    assertEquals("CONTAINS", function.functionName());
    assertFalse(function.distinct());
    assertEquals("post.content", ((ParsedPropertyExpression) child(contains, 0)).rawName());
    assertEquals(
        new LiteralValue.StringValue("Zulu"),
        ((ParsedLiteralExpression) child(contains, 1)).value());
    // Native appends the operator context's text, which starts with its own SP token.
    assertEquals("post.content  CONTAINS \"Zulu\"", contains.rawName());
  }

  @Test
  void startsWithAndEndsWithUseNativeFunctionNames() {
    ParsedExpression where =
        Parsed.where("MATCH (a) WHERE a.f STARTS WITH 'A' AND a.l ENDS  WITH 'z' RETURN a");
    assertEquals("STARTS_WITH", ((ParsedFunctionExpression) child(where, 0)).functionName());
    assertEquals("ENDS_WITH", ((ParsedFunctionExpression) child(where, 1)).functionName());
    assertEquals("a.l  ENDS  WITH 'z'", child(where, 1).rawName());
  }

  @Test
  void regexMatchUsesTheNativeFunctionName() {
    ParsedExpression where =
        Parsed.where("MATCH (a:Person) WHERE a.firstName =~ 'A.*' RETURN a.ID");
    ParsedFunctionExpression match = (ParsedFunctionExpression) where;
    assertEquals("REGEXP_FULL_MATCH", match.functionName());
    assertEquals("a.firstName", child(match, 0).rawName());
    assertEquals(
        new LiteralValue.StringValue("A.*"), ((ParsedLiteralExpression) child(match, 1)).value());
    assertEquals("a.firstName  =~ 'A.*'", match.rawName());
  }

  @Test
  void nullTestsAndInequality() {
    ParsedExpression where = Parsed.match(Parsed.benchmark(12)).where().orElseThrow();
    ParsedExpression isNotNull = child(where, 0);
    assertEquals(ExpressionType.IS_NOT_NULL, isNotNull.type());
    assertEquals(ExpressionType.PROPERTY, child(isNotNull, 0).type());
    assertEquals("c.content  IS NOT NULL", isNotNull.rawName());
    assertEquals(
        ExpressionType.IS_NULL, Parsed.where("MATCH (a) WHERE a.x IS NULL RETURN a").type());
    ParsedExpression notEquals = Parsed.match(Parsed.benchmark(11)).where().orElseThrow();
    assertEquals(ExpressionType.NOT_EQUALS, notEquals.type());
    assertEquals(ExpressionType.LITERAL, child(notEquals, 1).type());
  }

  @Test
  void countStarAndCountDistinct() {
    ParsedFunctionExpression countStar = (ParsedFunctionExpression) Parsed.returned("COUNT(*)");
    assertEquals("COUNT_STAR", countStar.functionName());
    assertTrue(countStar.children().isEmpty());
    assertEquals("COUNT(*)", countStar.rawName());
    ParsedFunctionExpression countDistinct =
        (ParsedFunctionExpression)
            Parsed.projection(Parsed.single("MATCH (p) RETURN COUNT(DISTINCT p.ID)"))
                .items()
                .get(0)
                .requireExpression();
    assertEquals("COUNT", countDistinct.functionName());
    assertTrue(countDistinct.distinct());
    assertEquals(1, countDistinct.children().size());
    assertEquals(ExpressionType.PROPERTY, countDistinct.children().get(0).type());
  }

  @Test
  void functionNamesFollowNativeRules() {
    // COUNT ( * ) keeps its whitespace in the raw name; a written count(...) keeps its case.
    assertEquals("COUNT ( * )", Parsed.returned("COUNT ( * )").rawName());
    assertEquals("count", ((ParsedFunctionExpression) Parsed.returned("count(1)")).functionName());
    ParsedFunctionExpression date =
        (ParsedFunctionExpression) Parsed.returned("DATE(\"1990-01-01\")");
    assertEquals("DATE", date.functionName());
    assertEquals("DATE(\"1990-01-01\")", date.rawName());
    assertEquals(
        new LiteralValue.StringValue("1990-01-01"),
        ((ParsedLiteralExpression) date.children().get(0)).value());
  }

  @Test
  void comparisonOverAnAggregate() {
    ParsedExpression liked =
        Parsed.projection(Parsed.benchmark(21)).items().get(0).requireExpression();
    assertEquals(ExpressionType.GREATER_THAN, liked.type());
    assertEquals("COUNT", ((ParsedFunctionExpression) child(liked, 0)).functionName());
    assertEquals(
        new LiteralValue.Int64Value(0), ((ParsedLiteralExpression) child(liked, 1)).value());
    assertEquals("COUNT(p.ID) > 0", liked.rawName());
    ParsedExpression distinct =
        Parsed.projection(Parsed.benchmark(22)).items().get(0).requireExpression();
    assertTrue(((ParsedFunctionExpression) child(distinct, 0)).distinct());
  }

  @Test
  void variablesAndNestedPropertiesKeepSourceTextAsRawName() {
    ParsedExpression property = Parsed.returned("`my var`.`first name`.x");
    assertEquals("x", ((ParsedPropertyExpression) property).propertyName());
    ParsedPropertyExpression inner = (ParsedPropertyExpression) child(property, 0);
    assertEquals("first name", inner.propertyName());
    assertEquals("my var", ((ParsedVariableExpression) child(inner, 0)).variableName());
    assertEquals("`my var`.`first name`.x", property.rawName());
  }

  @Test
  void parenthesesAreTransparent() {
    ParsedExpression where =
        Parsed.where("MATCH (a) WHERE (a.x = 1 OR a.y = 2) AND a.z = 3 RETURN a");
    assertEquals(ExpressionType.AND, where.type());
    assertEquals(ExpressionType.OR, child(where, 0).type());
    assertEquals("a.x = 1 OR a.y = 2 AND a.z = 3", where.rawName());
  }
}
