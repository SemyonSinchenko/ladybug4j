package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedPropertyExpression;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/** Literal typing, the native string-escape port, keywords, and escaped identifiers. */
class LiteralTransformTest {

  private static ParsedLiteralExpression literal(String text) {
    return (ParsedLiteralExpression) Parsed.returned(text);
  }

  private static LiteralValue value(String text) {
    return literal(text).value();
  }

  @Test
  void integersTakeTheFirstNativeTypeThatHoldsThem() {
    assertEquals(new LiteralValue.Int64Value(Long.MAX_VALUE), value("9223372036854775807"));
    assertEquals(new LiteralValue.Int64Value(Long.MIN_VALUE), value("-9223372036854775808"));
    assertEquals(
        new LiteralValue.Int128Value(new BigInteger("9223372036854775808")),
        value("9223372036854775808"));
    assertEquals(
        new LiteralValue.Int128Value(LiteralValue.INT128_MAX),
        value("170141183460469231731687303715884105727"));
    assertEquals(
        new LiteralValue.Int128Value(LiteralValue.INT128_MIN),
        value("-170141183460469231731687303715884105728"));
    assertEquals(
        new LiteralValue.Uint128Value(LiteralValue.INT128_MAX.add(BigInteger.ONE)),
        value("170141183460469231731687303715884105728"));
    assertEquals(
        new LiteralValue.Uint128Value(LiteralValue.UINT128_MAX),
        value("340282366920938463463374607431768211455"));
  }

  @Test
  void benchmarkIdentifiersAreInt64WithTheirDigitsAsRawName() {
    ParsedLiteralExpression id =
        (ParsedLiteralExpression)
            Parsed.where("MATCH (p) WHERE p.ID = 1649268446863 RETURN p").children().get(1);
    assertEquals(new LiteralValue.Int64Value(1649268446863L), id.value());
    assertEquals("1649268446863", id.rawName());
  }

  @Test
  void integersBeyondUint128FailWithTheNativeConversionMessage() {
    for (String id : new String[] {"literal-over-uint128", "literal-negative-below-int128"}) {
      OracleCorpus.Entry entry = OracleCorpus.entry(id);
      ConversionException failure =
          assertThrows(ConversionException.class, () -> Parser.parseQuery(entry.query()));
      OracleCorpus.assertSameOutcome(entry.message(), failure.getMessage(), entry.id());
      assertEquals(
          entry.query().substring("RETURN ".length()), failure.span().textOf(entry.query()));
    }
  }

  @Test
  void doublesWithALeadingZeroFailWithTheNativeConversionMessage() {
    for (String id :
        new String[] {"literal-double-leading-zero", "literal-double-leading-zero-exponent"}) {
      OracleCorpus.Entry entry = OracleCorpus.entry(id);
      ConversionException failure =
          assertThrows(ConversionException.class, () -> Parser.parseQuery(entry.query()));
      OracleCorpus.assertSameOutcome(entry.message(), failure.getMessage(), entry.id());
      assertEquals(
          entry.query().substring("RETURN ".length()), failure.span().textOf(entry.query()));
    }
    // Native checks the signed text, so a minus sign lets the leading zero pass.
    assertEquals(new LiteralValue.DoubleValue(-1.5), value("-01.5"));
  }

  @Test
  void negativeNumberLiteralsKeepTheSignInTheRawName() {
    ParsedLiteralExpression negative = literal("-5");
    assertEquals(new LiteralValue.Int64Value(-5), negative.value());
    assertEquals("-5", negative.rawName());
    assertEquals("-5", negative.span().textOf("RETURN -5"));
    assertEquals(new LiteralValue.Int64Value(2), value("--2"));
    assertEquals("2", literal("--2").rawName());
    assertEquals(new LiteralValue.DoubleValue(-3.5), value("- 3.5"));
    assertEquals("-3.5", literal("- 3.5").rawName());
    assertEquals("-1.5E3", literal("-1.5E3").rawName());
  }

  /**
   * Beyond native: native drops a property lookup on a number literal, so {@code RETURN 5.x}
   * returns 5; Ladybug4j keeps it, for the binder to reject.
   */
  @Test
  void aPropertyLookupOnANumberLiteralIsKept() {
    ParsedPropertyExpression property = (ParsedPropertyExpression) Parsed.returned("5.x");
    assertEquals("x", property.propertyName());
    assertEquals("5.x", property.rawName());
    assertEquals("5.x", property.span().textOf("RETURN 5.x"));
    ParsedLiteralExpression five = (ParsedLiteralExpression) property.child();
    assertEquals(new LiteralValue.Int64Value(5), five.value());
    // A minus sign negates the lookup instead of folding into the literal.
    ParsedFunctionExpression negate = (ParsedFunctionExpression) Parsed.returned("-5.x.y");
    assertEquals("NEGATE", negate.functionName());
    assertEquals("-5.x.y", negate.rawName());
    ParsedPropertyExpression outer = (ParsedPropertyExpression) negate.children().getFirst();
    assertEquals("y", outer.propertyName());
    assertEquals(
        new LiteralValue.Int64Value(5),
        ((ParsedLiteralExpression) ((ParsedPropertyExpression) outer.child()).child()).value());
  }

  @Test
  void doublesBooleansAndNull() {
    assertEquals(new LiteralValue.DoubleValue(1.5), value("1.5"));
    assertEquals(new LiteralValue.DoubleValue(0.5), value(".5"));
    assertEquals(new LiteralValue.DoubleValue(1.5e-3), value("1.5E-3"));
    assertEquals(new LiteralValue.DoubleValue(Double.POSITIVE_INFINITY), value("1e400"));
    assertEquals(new LiteralValue.DoubleValue(0.0), value("1e-400"));
    assertEquals(new LiteralValue.DoubleValue(0.0), value("0e5"));
    assertEquals(new LiteralValue.BooleanValue(true), value("TRUE"));
    assertEquals(new LiteralValue.BooleanValue(false), value("false"));
    assertEquals(new LiteralValue.NullValue(), value("NuLl"));
    assertEquals("NuLl", literal("NuLl").rawName());
  }

  @Test
  void stringEscapesFollowTheNativeTable() {
    assertEquals(
        new LiteralValue.StringValue("q\"s'b\\n\nt\tr\rf\fb\b\u00e9\uD83D\uDE00"),
        value("\"q\\\"s\\'b\\\\n\\nt\\tr\\rf\\fb\\b\\u00e9\\U0001F600\""));
    assertEquals(
        new LiteralValue.StringValue("q's\"b\\N\nT\tR\r\u6f22"),
        value("'q\\'s\\\"b\\\\N\\NT\\TR\\R\\u6F22'"));
    // Native keeps hex escapes verbatim.
    assertEquals(new LiteralValue.StringValue("\\x41\\X7a"), value("\"\\x41\\X7a\""));
    assertEquals("'a\\tb'", literal("'a\\tb'").rawName());
  }

  @Test
  void unicodeEscapesThatAreNotScalarValuesAreUnsupported() {
    // Native asserts on the \\U forms and emits unrepresentable CESU-8 bytes for surrogates.
    String[] literals = {
      "\"\\U00110000\"",
      "\"\\UFFFFFFFF\"",
      "\"\\U00E9\"",
      "\"\\U00E9xyz!\"",
      "'a\\uD800b'",
      "\"\\uDFFF\"",
      "\"\\uD83D\\uDE00\"",
      "\"\\U0000D800\""
    };
    for (String literal : literals) {
      String query = "RETURN " + literal;
      UnsupportedSyntaxException failure =
          assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(query), query);
      assertEquals(UnsupportedSyntax.INVALID_UNICODE_ESCAPE, failure.feature());
      assertEquals(literal, failure.span().textOf(query));
    }
    assertEquals(new LiteralValue.StringValue("\uFFFF\uD7FF"), value("\"\\uFFFF\\uD7FF\""));
    assertEquals(
        new LiteralValue.StringValue(new String(Character.toChars(0x10FFFF))),
        value("\"\\U0010FFFF\""));
    // A lowercase \\u reads four digits; the rest stays literal text, as in native.
    assertEquals(new LiteralValue.StringValue("\u00e9abcd"), value("\"\\u00e9abcd\""));
  }

  @Test
  void keywordsAreCaseInsensitive() {
    assertEquals(
        AstRenderer.render(
            Parser.parseQuery(
                "MATCH (p:Person) WHERE p.x IS NOT NULL RETURN DISTINCT p.y AS z ORDER BY z DESC"
                    + " LIMIT 1")),
        AstRenderer.render(
                Parser.parseQuery(
                    "match (p:Person) where p.x is not null return distinct p.y as z order by z"
                        + " desc limit 1"))
            .replace("is not null", "IS NOT NULL"));
  }

  @Test
  void escapedIdentifiersAreUnescaped() {
    ParsedPropertyExpression property =
        (ParsedPropertyExpression)
            Parsed.projection(Parsed.single("MATCH (p:Person) RETURN p.`first name`"))
                .items()
                .get(0)
                .requireExpression();
    assertEquals("first name", property.propertyName());
    assertEquals("p.`first name`", property.rawName());
    assertEquals(
        "a`b",
        Parsed.match(Parsed.single("MATCH (`a``b`) RETURN 1"))
            .patternElements()
            .get(0)
            .firstNode()
            .variable()
            .orElseThrow());
  }

  @Test
  void anEmptyEscapedIdentifierFailsWithTheNativeEmptyTokenMessage() {
    OracleCorpus.Entry entry = OracleCorpus.entry("error-empty-token");
    ParserException failure =
        assertThrows(ParserException.class, () -> Parser.parseQuery(entry.query()));
    OracleCorpus.assertSameOutcome(entry.message(), failure.getMessage(), entry.id());
    assertEquals("``", failure.span().textOf(entry.query()));
  }
}
