package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryPart;
import io.github.semyonsinchenko.ladybug4j.parser.query.ReadingClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@code OPTIONAL MATCH} clauses, transformed as native {@code transformMatch} does. */
class OptionalMatchTransformTest {

  private static MatchClause match(ReadingClause clause) {
    assertTrue(clause instanceof MatchClause, clause.toString());
    return (MatchClause) clause;
  }

  @Test
  void optionalMatchAfterAMatch() {
    String query =
        "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID,"
            + " b.ID";
    List<ReadingClause> clauses = Parsed.single(query).readingClauses();
    assertEquals(2, clauses.size());
    MatchClause first = match(clauses.get(0));
    assertEquals(MatchClauseType.MATCH, first.matchClauseType());
    assertTrue(first.where().isEmpty());
    MatchClause second = match(clauses.get(1));
    assertEquals(MatchClauseType.OPTIONAL_MATCH, second.matchClauseType());
    assertEquals("b.ID > 3", second.where().orElseThrow().rawName());
    assertEquals(
        "OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3", second.span().textOf(query));
  }

  @Test
  void optionalMatchAsTheFirstClause() {
    List<ReadingClause> clauses =
        Parsed.single("OPTIONAL MATCH (a:Person) RETURN a.ID").readingClauses();
    assertEquals(1, clauses.size());
    assertEquals(MatchClauseType.OPTIONAL_MATCH, match(clauses.get(0)).matchClauseType());
  }

  @Test
  void optionalMatchInsideAWithPart() {
    SingleQuery single =
        Parsed.single(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WITH a, b OPTIONAL MATCH"
                + " (b)-[:knows]->(c:Person) RETURN a.ID, c.ID");
    QueryPart part = single.queryParts().get(0);
    assertEquals(
        List.of(MatchClauseType.MATCH, MatchClauseType.OPTIONAL_MATCH),
        part.readingClauses().stream().map(c -> match(c).matchClauseType()).toList());
    assertEquals(1, single.readingClauses().size());
    assertEquals(
        MatchClauseType.OPTIONAL_MATCH, match(single.readingClauses().get(0)).matchClauseType());
  }

  @Test
  void retiredCode() {
    assertTrue(
        Arrays.stream(UnsupportedSyntax.values())
            .noneMatch(f -> f.name().equals("OPTIONAL_MATCH") || f.stableCode() == 42));
  }

  @Test
  void joinHintOnAnOptionalMatch() {
    String query =
        "MATCH (a:Person) OPTIONAL MATCH (a)-[e:knows]->(b:Person) HINT a JOIN (e JOIN b) RETURN"
            + " a.ID";
    UnsupportedSyntaxException failure =
        assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(query));
    assertEquals(UnsupportedSyntax.JOIN_HINT, failure.feature());
    assertEquals("HINT a JOIN (e JOIN b)", failure.span().textOf(query));
  }

  @Test
  void unsupportedStructureInsideAnOptionalPattern() {
    for (String relationship :
        List.of(
            "-[e* SHORTEST 1..2]->",
            "-[e* ALL SHORTEST 1..2]->",
            "-[e* WSHORTEST(w) 1..2]->",
            "-[e* ALL WSHORTEST(w) 1..2]->")) {
      String query = "MATCH (a) OPTIONAL MATCH (a)" + relationship + "(b) RETURN b";
      UnsupportedSyntaxException failure =
          assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(query));
      assertEquals(UnsupportedSyntax.RECURSIVE_RELATIONSHIP, failure.feature(), query);
      assertEquals(relationship, failure.span().textOf(query));
      assertEquals("LBJ-parser-unsupported-patterns", failure.diagnosticId(), query);
    }
  }
}
