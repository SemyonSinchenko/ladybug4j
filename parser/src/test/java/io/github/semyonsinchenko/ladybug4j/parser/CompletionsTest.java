package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.Completions.IdentifierPosition;
import java.util.List;
import org.junit.jupiter.api.Test;

class CompletionsTest {

  private static Completions atEnd(String text) {
    return Parser.completions(text, text.codePointCount(0, text.length()));
  }

  @Test
  void afterAPatternTheClauseContinuationsAreKeywords() {
    Completions completions = atEnd("MATCH (n) ");
    assertTrue(completions.keywords().containsAll(List.of("RETURN", "WHERE", "MATCH", "WITH")));
    assertFalse(completions.keywords().contains("LIMIT"), "LIMIT needs a RETURN first");
    assertEquals(IdentifierPosition.NONE, completions.identifier());
    assertEquals(10, completions.replaceStart());

    Completions partial = atEnd("MATCH (n) RET");
    assertEquals(completions.keywords(), partial.keywords(), "the partial word is not parsed");
    assertEquals(10, partial.replaceStart());
  }

  @Test
  void afterAProjectionTheModifiersUseTheirKeywordText() {
    Completions completions = atEnd("MATCH (n) RETURN n ");
    // The SKIP token is named L_SKIP; its display text is the word the lexer rule spells.
    assertTrue(completions.keywords().containsAll(List.of("AS", "ORDER", "SKIP", "LIMIT", "AND")));
    assertFalse(completions.keywords().contains("WHERE"));
    assertFalse(completions.identifierExpected());
  }

  @Test
  void afterAColonTheIdentifierIsALabelOrARelationshipType() {
    Completions label = atEnd("MATCH (n:Per");
    assertEquals(IdentifierPosition.NODE_LABEL, label.identifier());
    assertEquals(9, label.replaceStart());
    // Non-reserved keywords are accepted there only as identifiers, so none is a keyword.
    assertEquals(List.of(), label.keywords());

    Completions rel = atEnd("MATCH (a)-[r:");
    assertEquals(IdentifierPosition.REL_TYPE, rel.identifier());
    assertEquals(13, rel.replaceStart());
  }

  @Test
  void afterADotOrInAPropertyMapTheIdentifierIsAProperty() {
    assertEquals(IdentifierPosition.PROPERTY, atEnd("MATCH (n) WHERE n.").identifier());
    assertEquals(IdentifierPosition.PROPERTY, atEnd("MATCH (n) WHERE n.fir").identifier());
    assertEquals(IdentifierPosition.PROPERTY, atEnd("MATCH (n {").identifier());
  }

  @Test
  void inAnExpressionAnyIdentifierAndTheExpressionKeywordsAreAccepted() {
    Completions completions = atEnd("MATCH (n) RETURN ");
    assertEquals(IdentifierPosition.OTHER, completions.identifier());
    assertTrue(completions.keywords().containsAll(List.of("COUNT", "CASE", "NOT", "DISTINCT")));
  }

  @Test
  void emptyTextOffersStatementStarters() {
    Completions completions = atEnd("");
    assertTrue(completions.keywords().containsAll(List.of("MATCH", "RETURN", "UNWIND")));
    assertFalse(completions.keywords().contains("WHERE"));
    assertEquals(IdentifierPosition.NONE, completions.identifier());
    assertEquals(0, completions.replaceStart());
    assertEquals(completions.keywords(), atEnd("M").keywords());
  }

  @Test
  void malformedTextReturnsNormallyWithoutCandidates() {
    for (String text :
        new String[] {"MATCH (n:)) WHERE", "MATCH (n) WHERE n.x = 'open", ")))", "MATCH (n:`"}) {
      Completions completions = atEnd(text);
      assertEquals(List.of(), completions.keywords(), text);
      assertFalse(completions.identifierExpected(), text);
    }
  }

  @Test
  void theCursorIsACodePointOffsetWithinTheText() {
    assertThrows(IllegalArgumentException.class, () -> Parser.completions("MATCH", -1));
    assertThrows(IllegalArgumentException.class, () -> Parser.completions("MATCH", 6));
    String text = "MATCH (😀:Per";
    assertThrows(IllegalArgumentException.class, () -> Parser.completions(text, 13));
    Completions completions = Parser.completions(text, 12);
    assertEquals(9, completions.replaceStart());
    // A cursor inside the text completes the word before it and ignores the rest.
    Completions middle = Parser.completions("MATCH (n) RETURN n", 9);
    assertEquals(9, middle.replaceStart());
    assertEquals(atEnd("MATCH (n)"), middle);
  }
}
