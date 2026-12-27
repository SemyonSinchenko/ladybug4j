package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The native trim, empty-input rejection, statement splitting, and span coordinates. */
class ParserEntryTest {

  private static final String EMPTY =
      "Parser exception: Cannot parse empty query. This should be handled in connection.";

  @Test
  void emptyAndWhitespaceOnlyInputFailWithoutAPosition() {
    for (String query : new String[] {"", " ", "\n\t \r\n\u000b\f"}) {
      ParserException failure = assertThrows(ParserException.class, () -> Parser.parseQuery(query));
      assertEquals(EMPTY, failure.getMessage());
      assertEquals(0, failure.line());
      assertEquals(0, failure.offset());
      assertNull(failure.span());
    }
  }

  @Test
  void commentOnlyInputIsASyntaxErrorAsInNative() {
    OracleCorpus.Entry entry = OracleCorpus.entry("error-comment-only");
    ParserException failure =
        assertThrows(ParserException.class, () -> Parser.parseQuery(entry.query()));
    OracleCorpus.assertSameOutcome(entry.message(), failure.getMessage(), entry.id());
    assertEquals(new SourceSpan(17, 17, 1, 17), failure.span());
  }

  @Test
  void nonAsciiWhitespaceIsNotTrimmed() {
    // U+00A0 is not C-locale whitespace, so native lexes it as an SP token instead.
    List<Statement> statements = Parser.parseQuery(" MATCH (a) RETURN a");
    assertEquals(new SourceSpan(1, 19, 1, 1), statements.get(0).span());
  }

  @Test
  void commentsAndWhitespaceBetweenClausesChangeOnlySpans() {
    assertEquals(
        withoutSpans("MATCH (p:Person) RETURN p.firstName"),
        withoutSpans(OracleCorpus.entry("variant-leading-newlines-and-indent").query()));
    assertEquals(
        withoutSpans(
            "MATCH (p:Person)-[:personIsLocatedIn]->(pl:Place), (p)-[:hasInterest]->(t:Tag)"
                + " WHERE pl.name = \"Glasgow\" AND t.name = \"Napoleon\""
                + " RETURN p.firstName, p.lastName"),
        withoutSpans(OracleCorpus.entry("variant-comments-between-clauses").query()));
  }

  /** The AST rendering with every {@code @start..end line:column} span removed. */
  private static String withoutSpans(String query) {
    return AstRenderer.render(Parser.parseQuery(query))
        .replaceAll(" @\\d+\\.\\.\\d+ \\d+:\\d+", "");
  }

  @Test
  void multipleStatementsKeepSourceOrderAndOwnSpans() {
    String query = "MATCH (a:Person) RETURN a.ID;\n  MATCH (b:Place) RETURN b.name ;";
    List<Statement> statements = Parser.parseQuery(query);
    assertEquals(2, statements.size());
    assertEquals("MATCH (a:Person) RETURN a.ID", statements.get(0).span().textOf(query));
    assertEquals("MATCH (b:Place) RETURN b.name", statements.get(1).span().textOf(query));
    assertEquals(2, statements.get(1).span().line());
    assertEquals(2, statements.get(1).span().column());
  }

  @Test
  void theStatementListIsUnmodifiable() {
    List<Statement> statements = Parser.parseQuery("RETURN 1");
    assertThrows(UnsupportedOperationException.class, () -> statements.add(statements.get(0)));
  }

  @Test
  void leadingBlankLinesShiftOnlyTheOriginalInputSpan() {
    OracleCorpus.Entry entry = OracleCorpus.entry("position-leading-blank-lines");
    ParserException failure =
        assertThrows(ParserException.class, () -> Parser.parseQuery(entry.query()));
    assertEquals(3, failure.line());
    assertEquals(13, failure.offset());
    // The trimmed prefix is "\n\n   ": native line 3 is original line 5.
    assertEquals(new SourceSpan(29, 31, 5, 13), failure.span());
    assertEquals("!=", failure.span().textOf(entry.query()));
  }

  @Test
  void leadingIndentShiftsTheFirstLineColumn() {
    String query = "\n   MATCH (a) WHERE a.x != 1 RETURN a";
    ParserException failure = assertThrows(ParserException.class, () -> Parser.parseQuery(query));
    assertEquals(1, failure.line());
    assertEquals(20, failure.offset());
    assertEquals(new SourceSpan(24, 26, 2, 23), failure.span());
  }

  @Test
  void multibyteTextBeforeAnErrorCountsCodePoints() {
    OracleCorpus.Entry entry = OracleCorpus.entry("position-multibyte-before-error");
    ParserException failure =
        assertThrows(ParserException.class, () -> Parser.parseQuery(entry.query()));
    OracleCorpus.assertOffsetOnOffendingToken(entry, failure.offset());
    // "RETURN 'éé漢🙂' + ;": the emoji is two UTF-16 chars but one code point.
    assertEquals(new SourceSpan(16, 17, 1, 16), failure.span());
    assertEquals(";", failure.span().textOf(entry.query()));
  }

  @Test
  void expressionSpansCoverTheirTextAndPointAtTheFirstToken() {
    String query =
        "\n        MATCH (p:Person)<-[:postHasCreator]-(post:Post)\n"
            + "        WHERE p.firstName = \"Lei\" AND p.lastName = \"Zhang\"\n"
            + "          AND post.content CONTAINS \"Zulu\"\n"
            + "        RETURN post.ID;\n    ";
    ParsedExpression where = Parsed.match(Parsed.single(query)).where().orElseThrow();
    assertEquals(
        "p.firstName = \"Lei\" AND p.lastName = \"Zhang\"\n          AND post.content CONTAINS"
            + " \"Zulu\"",
        where.span().textOf(query));
    assertEquals(3, where.span().line());
    assertEquals(14, where.span().column());
  }

  @Test
  void spansSkipSurroundingWhitespaceAndComments() {
    String query = "MATCH (a:Person) RETURN /* c */ DISTINCT a.ID";
    assertEquals("DISTINCT a.ID", Parsed.projection(Parsed.single(query)).span().textOf(query));
  }
}
