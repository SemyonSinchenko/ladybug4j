package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import org.junit.jupiter.api.Test;

/** {@code CAST}, transformed as native {@code transformFunctionInvocation} does (change 121). */
class CastTransformTest {

  private static ParsedFunctionExpression cast(String expression) {
    ParsedFunctionExpression function =
        assertInstanceOf(ParsedFunctionExpression.class, Parsed.returned(expression));
    assertEquals("CAST", function.functionName());
    assertEquals(2, function.children().size());
    return function;
  }

  private static String typeName(ParsedFunctionExpression cast) {
    ParsedLiteralExpression literal =
        assertInstanceOf(ParsedLiteralExpression.class, cast.children().get(1));
    return assertInstanceOf(LiteralValue.StringValue.class, literal.value()).value();
  }

  @Test
  void castWithAsAppendsTheTypeNameLiteral() {
    ParsedFunctionExpression cast = cast("CAST(1 AS INT8)");
    assertEquals("CAST(1 AS INT8)", cast.rawName());
    assertEquals("1", cast.children().get(0).rawName());
    assertEquals("INT8", typeName(cast));
    // Native's ParsedLiteralExpression(Value) carries no raw name.
    assertEquals("", cast.children().get(1).rawName());
  }

  @Test
  void castWithACommaKeepsBothArguments() {
    ParsedFunctionExpression cast = cast("CAST(1, 'UINT16')");
    assertEquals("UINT16", typeName(cast));
    assertEquals("'UINT16'", cast.children().get(1).rawName());
  }

  @Test
  void typeNamesKeepTheirSourceSpelling() {
    assertEquals("int8", typeName(cast("CAST(1 AS int8)")));
  }

  @Test
  void nestedTypeNamesFollowNativeRendering() {
    assertEquals("INT8[]", typeName(cast("CAST([1] AS INT8[])")));
    assertEquals("INT8[2][]", typeName(cast("CAST(NULL AS INT8[2][])")));
    assertEquals(
        "STRUCT(a INT64,b STRING[2])",
        typeName(cast("CAST(NULL AS STRUCT(a INT64, b STRING[2]))")));
    assertEquals("MAP(STRING,INT64)", typeName(cast("CAST(NULL AS MAP(STRING, INT64))")));
    assertEquals(
        "UNION(x INT64,y STRING)", typeName(cast("CAST(NULL AS UNION(x INT64, y STRING))")));
    // Native transformDecimalType returns the context text, spaces included.
    assertEquals("DECIMAL(18, 3)", typeName(cast("CAST(1 AS DECIMAL(18, 3))")));
  }
}
