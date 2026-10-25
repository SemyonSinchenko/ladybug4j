package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import org.junit.jupiter.api.Test;

/** Accepted syntax outside the subset fails at its first construct, with no partial result. */
class UnsupportedSyntaxTest {

  private static UnsupportedSyntaxException reject(String query) {
    return assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(query));
  }

  @Test
  void aWriteClauseIsNeverDropped() {
    String query = "MATCH (a:Person) SET a.x = 1 RETURN a";
    UnsupportedSyntaxException failure = reject(query);
    assertEquals(UnsupportedSyntax.SET_CLAUSE, failure.feature());
    assertEquals("SET a.x = 1", failure.span().textOf(query));
    assertEquals("LBJ-parser-unsupported-clauses", failure.diagnosticId());
    assertEquals("UnsupportedClauses", failure.contract());
  }

  @Test
  void unsupportedStatementKindsNameTheirStatementType() {
    String[][] cases = {
      {"CREATE NODE TABLE T(id INT64, PRIMARY KEY(id))", "CREATE_TABLE"},
      {"BEGIN TRANSACTION", "TRANSACTION"},
      {"COPY T FROM 'x.csv'", "COPY_FROM"},
    };
    for (String[] c : cases) {
      UnsupportedSyntaxException failure = reject(c[0]);
      assertEquals(c[1], failure.feature().stableName());
      assertEquals(c[0], failure.span().textOf(c[0]));
      assertEquals("LBJ-parser-unsupported-statements", failure.diagnosticId());
    }
  }

  @Test
  void noStatementIsReturnedWhenALaterStatementIsUnsupported() {
    UnsupportedSyntaxException failure =
        reject("MATCH (a:Person) RETURN a.ID; MATCH (b) RETURN b.x + 1;");
    assertEquals(UnsupportedSyntax.ARITHMETIC_OPERATOR, failure.feature());
  }

  @Test
  void theFirstConstructInSourceOrderWins() {
    String query = "MATCH (a)-[e*2]->(b) WHERE a.x = $p RETURN *";
    assertEquals(UnsupportedSyntax.RECURSIVE_RELATIONSHIP, reject(query).feature());
    assertEquals(
        UnsupportedSyntax.PARAMETER, reject("MATCH (a) WHERE a.x = $p RETURN *").feature());
    assertEquals(UnsupportedSyntax.STAR_PROJECTION, reject("MATCH (a) RETURN *").feature());
    // WITH precedes its projection in source order.
    assertEquals(UnsupportedSyntax.WITH, reject("MATCH (a) WITH [1] AS x RETURN x").feature());
    assertEquals(UnsupportedSyntax.UNWIND, reject("UNWIND [1] AS x RETURN [x]").feature());
  }

  @Test
  void explainAndProfileAreRejectedBeforeTheirStatement() {
    assertEquals(UnsupportedSyntax.EXPLAIN, reject("EXPLAIN LOGICAL RETURN [1]").feature());
    assertEquals(UnsupportedSyntax.PROFILE, reject("PROFILE RETURN 1").feature());
  }

  @Test
  void unsupportedSyntaxIsTheStableUnsupportedFeatureError() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> Parser.parseQuery("RETURN CASE WHEN true THEN 1 END"));
    assertEquals("LBJ-parser-unsupported-expressions", failure.diagnosticId());
    assertTrue(
        failure.getMessage().contains("CASE_EXPRESSION at line 1, column 7"), failure.getMessage());
  }
}
