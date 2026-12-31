package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedPropertyExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionItem;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Differential test against the v0.22.1 liblbug oracle record: every corpus entry is accepted or
 * rejected as native does, diagnostics have native's category and quoted fragments, syntax errors
 * name native's line and point at native's offending token, and accepted-but-unsupported entries
 * name their feature and exact span.
 */
class OracleCorpusTest {

  @TestFactory
  Stream<DynamicTest> everyEntryMatchesTheNativeOutcome() {
    return OracleCorpus.entries().stream()
        .map(entry -> DynamicTest.dynamicTest(entry.id(), () -> check(entry)));
  }

  private static void check(OracleCorpus.Entry entry) {
    switch (entry.intent()) {
      case "parsed" -> {
        List<Statement> statements = Parser.parseQuery(entry.query());
        assertFalse(statements.isEmpty());
        for (Statement statement : statements) {
          assertEquals(StatementType.QUERY, statement.statementType());
        }
        if (entry.columns() != null) {
          checkColumns(statements, entry.columns());
        }
      }
      // Native parses the query but drops part of it; Ladybug4j keeps it, so the native columns
      // describe the defect, and unit tests pin Ladybug4j's parse.
      case "beyond-native" -> {
        List<Statement> statements = Parser.parseQuery(entry.query());
        assertEquals(1, statements.size());
        assertEquals(StatementType.QUERY, statements.get(0).statementType());
      }
      case "parser-error" -> {
        ParserException failure =
            assertThrows(ParserException.class, () -> Parser.parseQuery(entry.query()));
        OracleCorpus.assertSameOutcome(entry.message(), failure.getMessage(), entry.id());
        assertEquals(entry.line(), failure.line());
        OracleCorpus.assertOffsetOnOffendingToken(entry, failure.offset());
      }
      case "conversion-error" -> {
        ConversionException failure =
            assertThrows(ConversionException.class, () -> Parser.parseQuery(entry.query()));
        OracleCorpus.assertSameOutcome(entry.message(), failure.getMessage(), entry.id());
      }
      // Ladybug4j reports a native internal assertion as unsupported syntax at the construct.
      case "unsupported", "native-assertion" -> {
        UnsupportedSyntaxException failure =
            assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(entry.query()));
        assertEquals(entry.feature(), failure.feature().stableName());
        assertEquals(entry.span(), failure.span().textOf(entry.query()));
        assertEquals(
            ParserContracts.unsupported(failure.feature().category()).diagnosticId(),
            failure.diagnosticId());
      }
      default -> fail("unknown intent " + entry.intent());
    }
  }

  /**
   * Native column names come from the binder (alias, else the bound expression's text), so only the
   * parts the parser determines are compared: one column per item, explicit aliases, and the
   * printed values of string and integer literals, which pin the escape port and integer typing.
   */
  private static void checkColumns(List<Statement> statements, List<String> columns) {
    assertEquals(1, statements.size());
    RegularQuery query = (RegularQuery) statements.get(0);
    List<ProjectionItem> items =
        query.singleQueries().get(0).returnClause().projectionBody().items();
    // The binder expands a star against the scope, and a property star against its value, so
    // their columns are not the parser's.
    if (items.stream()
        .anyMatch(
            item ->
                item.kind() == ProjectionItem.Kind.STAR
                    || item.expression().orElse(null) instanceof ParsedPropertyExpression property
                        && property.isStar())) {
      return;
    }
    assertEquals(columns.size(), items.size());
    for (int i = 0; i < items.size(); i++) {
      ProjectionItem item = items.get(i);
      if (item.alias().isPresent()) {
        assertEquals(columns.get(i), item.alias().get());
      } else if (item.expression().orElse(null) instanceof ParsedLiteralExpression literal) {
        switch (literal.value()) {
          case LiteralValue.StringValue string -> assertEquals(columns.get(i), string.value());
          case LiteralValue.Int64Value int64 ->
              assertEquals(columns.get(i), Long.toString(int64.value()));
          case LiteralValue.Int128Value int128 ->
              assertEquals(columns.get(i), int128.value().toString());
          case LiteralValue.Uint128Value uint128 ->
              assertEquals(columns.get(i), uint128.value().toString());
          default -> {}
        }
      }
    }
  }

  @Test
  void everyUnsupportedSyntaxValueHasACorpusEntry() {
    assertTrue(
        uncovered(OracleCorpus.entries()).isEmpty(),
        "uncovered: " + uncovered(OracleCorpus.entries()));
  }

  @Test
  void theCoverageCheckDetectsAMissingEntry() {
    List<OracleCorpus.Entry> withoutJoinHint = new ArrayList<>();
    for (OracleCorpus.Entry entry : OracleCorpus.entries()) {
      if (!"JOIN_HINT".equals(entry.feature())) {
        withoutJoinHint.add(entry);
      }
    }
    assertEquals(EnumSet.of(UnsupportedSyntax.JOIN_HINT), uncovered(withoutJoinHint));
  }

  private static Set<UnsupportedSyntax> uncovered(List<OracleCorpus.Entry> entries) {
    Set<UnsupportedSyntax> missing = EnumSet.allOf(UnsupportedSyntax.class);
    for (OracleCorpus.Entry entry : entries) {
      if ("unsupported".equals(entry.intent())) {
        assertEquals("parsed", entry.outcome(), entry.id() + ": native must accept it");
        missing.remove(UnsupportedSyntax.valueOf(entry.feature()));
      }
    }
    return missing;
  }

  @Test
  void anErrorInALaterStatementReturnsNothing() {
    OracleCorpus.Entry entry = OracleCorpus.entry("error-later-statement");
    assertThrows(ParserException.class, () -> Parser.parseQuery(entry.query()));
    OracleCorpus.Entry unsupported = OracleCorpus.entry("unsupported-statement-after-supported");
    assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(unsupported.query()));
  }
}
