package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Native {@code transformStructLiteral} and the named-argument branch of {@code
 * transformFunctionInvocation} at {@code v0.22.1}: the {@code STRUCT_PACK} lowering, optional
 * argument names in source order, raw names and spans, and the absence of a map literal.
 */
class StructAndNamedArgumentTransformTest {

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
  void structLiteralFieldsBecomeNamedStructPackChildren() {
    String expression = "{a: 1, \"b c\": 'x', `d e`: [1]}";
    String query = "RETURN " + expression;
    ParsedFunctionExpression pack = function(Parsed.returned(expression), "STRUCT_PACK");
    assertEquals(expression, pack.rawName(), "native raw name is the literal's text");
    assertEquals(expression, pack.span().textOf(query));
    assertEquals(List.of("a", "b c", "d e"), pack.optionalArgumentNames());

    assertEquals(3, pack.children().size());
    assertEquals(new LiteralValue.Int64Value(1), literal(pack.children().get(0)));
    assertEquals(new LiteralValue.StringValue("x"), literal(pack.children().get(1)));
    function(pack.children().get(2), "LIST_CREATION");
    for (int i = 0; i < pack.children().size(); i++) {
      assertEquals(pack.optionalArgumentNames().get(i), pack.optionalArgumentName(i));
    }
  }

  @Test
  void structLiteralKeepsSourceOrderAndNestedShapes() {
    ParsedFunctionExpression outer =
        function(Parsed.returned("{b: {c: 1}, a: NULL}"), "STRUCT_PACK");
    assertEquals(List.of("b", "a"), outer.optionalArgumentNames());
    ParsedFunctionExpression inner = function(outer.children().get(0), "STRUCT_PACK");
    assertEquals(List.of("c"), inner.optionalArgumentNames());
    assertEquals(new LiteralValue.NullValue(), literal(outer.children().get(1)));
  }

  @Test
  void namedArgumentsBecomeChildrenWithTheirNames() {
    String query = "RETURN union_value(age := 36), struct_pack(a := 1, b := 2), size(x := [1])";
    List<ParsedExpression> items =
        Parsed.projection(Parsed.single(query)).items().stream()
            .map(item -> item.requireExpression())
            .toList();
    assertEquals(3, items.size());

    ParsedFunctionExpression unionValue = function(items.get(0), "union_value");
    assertEquals(List.of("age"), unionValue.optionalArgumentNames());
    assertEquals(new LiteralValue.Int64Value(36), literal(unionValue.children().get(0)));

    ParsedFunctionExpression structPack = function(items.get(1), "struct_pack");
    assertEquals(List.of("a", "b"), structPack.optionalArgumentNames());

    ParsedFunctionExpression size = function(items.get(2), "size");
    assertEquals("x", size.optionalArgumentName(0));
    assertEquals(List.of("x"), size.optionalArgumentNames());
    function(size.children().get(0), "LIST_CREATION");
  }

  @Test
  void positionalAndNamedArgumentsShareTheChildOrder() {
    ParsedFunctionExpression call = function(Parsed.returned("f(1, y := 2, 3)"), "f");
    assertEquals(3, call.children().size());
    // Native appends names as it meets them, so only child 0 is named by the list.
    assertEquals(List.of("y"), call.optionalArgumentNames());
    assertEquals("y", call.optionalArgumentName(0));
    assertNull(call.optionalArgumentName(1));
    assertNull(call.optionalArgumentName(2));
  }

  @Test
  void mapCallStaysAnOrdinaryFunctionBecauseTheGrammarHasNoMapLiteral() {
    ParsedFunctionExpression map = function(Parsed.returned("map(['a'], [1])"), "map");
    assertEquals(2, map.children().size());
    assertTrue(map.optionalArgumentNames().isEmpty());
    function(map.children().get(0), "LIST_CREATION");
    function(map.children().get(1), "LIST_CREATION");
  }

  @Test
  void perChildAliasesAttachToTheNamedChildOnly() {
    // Native keeps the index-based list and the per-child alias separately: with a mixed call the
    // name lands in optionalArguments, but the alias is on child 1 only.
    ParsedFunctionExpression mixed = function(Parsed.returned("size(1, x := [1])"), "size");
    assertEquals(List.of("x"), mixed.optionalArgumentNames());
    assertEquals("x", mixed.optionalArgumentName(0), "native consumes names by child index");
    assertNull(mixed.childAlias(0), "the positional child carries no alias");
    assertEquals("x", mixed.childAlias(1), "the named child carries the alias");
    assertEquals(List.of("", "x"), mixed.childAliases());

    ParsedFunctionExpression leading = function(Parsed.returned("size(x := [1])"), "size");
    assertEquals("x", leading.optionalArgumentName(0));
    assertEquals("x", leading.childAlias(0));

    ParsedFunctionExpression pack = function(Parsed.returned("{a: 1, b: 2}"), "STRUCT_PACK");
    assertEquals(List.of("a", "b"), pack.optionalArgumentNames());
    assertNull(pack.childAlias(0), "struct fields set no child alias in native");
    assertNull(pack.childAlias(1));

    ParsedFunctionExpression lambda =
        function(Parsed.returned("list_transform(xs, x -> x)"), "list_transform");
    assertNull(lambda.childAlias(0));
    assertNull(lambda.childAlias(1));
  }
}
