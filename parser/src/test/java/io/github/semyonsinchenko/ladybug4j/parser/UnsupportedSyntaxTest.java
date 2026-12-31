package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.parser.model.QueryRelType;
import io.github.semyonsinchenko.ladybug4j.parser.query.RecursiveRelPatternInfo;
import io.github.semyonsinchenko.ladybug4j.parser.query.RelPattern;
import java.util.List;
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
        reject("MATCH (a:Person) RETURN a.ID; MATCH (b) RETURN b.x!;");
    assertEquals(UnsupportedSyntax.UNARY_OPERATOR, failure.feature());
  }

  @Test
  void theFirstConstructInSourceOrderWins() {
    // A variable-length pattern and a star lookup transform, so the factorial is the first
    // rejection.
    String query = "MATCH (a)-[e*2]->(b) WHERE a.x & 1 = 0 RETURN a.*, a.y!";
    UnsupportedSyntaxException failure = reject(query);
    assertEquals(UnsupportedSyntax.UNARY_OPERATOR, failure.feature());
    assertEquals("a.y!", failure.span().textOf(query));
    // A WITH part is transformed in source order, so its unsupported content comes first.
    assertEquals(
        UnsupportedSyntax.UNARY_OPERATOR,
        reject("MATCH (a) WITH a.x! AS x UNWIND [1] AS y RETURN x").feature());
  }

  /** {@code UNWIND} transforms into its expression and alias. */
  @Test
  void unwindTransforms() {
    var unwind =
        (io.github.semyonsinchenko.ladybug4j.parser.query.UnwindClause)
            Parsed.single("UNWIND [1, 2] AS x RETURN x").readingClauses().getFirst();
    assertEquals("x", unwind.alias());
    assertEquals("UNWIND [1, 2] AS x", unwind.span().textOf("UNWIND [1, 2] AS x RETURN x"));
  }

  /** An in-query CALL keeps its function, WHERE and YIELD items. */
  @Test
  void inQueryCallTransforms() {
    String query = "CALL table_info('Person') WHERE name <> 'ID' YIELD name AS n, type RETURN n";
    var call =
        (io.github.semyonsinchenko.ladybug4j.parser.query.CallClause)
            Parsed.single(query).readingClauses().getFirst();
    var function =
        (io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression)
            call.function();
    assertEquals("table_info", function.functionName());
    assertEquals(1, function.children().size());
    assertEquals("name <> 'ID'", call.where().orElseThrow().span().textOf(query));
    assertEquals(
        List.of(
            new io.github.semyonsinchenko.ladybug4j.parser.query.CallClause.YieldItem(
                "name", java.util.Optional.of("n")),
            new io.github.semyonsinchenko.ladybug4j.parser.query.CallClause.YieldItem(
                "type", java.util.Optional.empty())),
        call.yieldItems());
    var bare =
        (io.github.semyonsinchenko.ladybug4j.parser.query.CallClause)
            Parsed.single("CALL show_tables() RETURN name").readingClauses().getFirst();
    assertTrue(bare.where().isEmpty());
    assertTrue(bare.yieldItems().isEmpty());
  }

  /**
   * Every shortest kind transforms, with its bounds, and a weighted kind with the property key of
   * {@code WSHORTEST(...)}.
   */
  @Test
  void everyShortestKindTransforms() {
    Object[][] cases = {
      {"MATCH (a)-[e* SHORTEST 1..3]->(b) RETURN b.ID", QueryRelType.SHORTEST, null},
      {"MATCH (a)-[e* ALL SHORTEST 1..3]->(b) RETURN b.ID", QueryRelType.ALL_SHORTEST, null},
      {"MATCH (a)-[e* WSHORTEST(w) 1..3]->(b) RETURN b.ID", QueryRelType.WEIGHTED_SHORTEST, "w"},
      {
        "MATCH (a)-[e* ALL WSHORTEST(w) 1..3]->(b) RETURN b.ID",
        QueryRelType.ALL_WEIGHTED_SHORTEST,
        "w"
      },
    };
    for (Object[] c : cases) {
      RelPattern rel =
          Parsed.match(Parsed.single((String) c[0]))
              .patternElements()
              .getFirst()
              .chains()
              .getFirst()
              .relationship();
      assertEquals(c[1], rel.relType(), (String) c[0]);
      RecursiveRelPatternInfo info = rel.recursive().orElseThrow();
      assertEquals("1", info.lowerBound());
      assertEquals("3", info.upperBound());
      assertEquals(java.util.Optional.ofNullable((String) c[2]), info.weightProperty());
    }
  }

  @Test
  void explainAndProfileAreRejectedBeforeTheirStatement() {
    assertEquals(UnsupportedSyntax.EXPLAIN, reject("EXPLAIN LOGICAL RETURN [1]").feature());
    assertEquals(UnsupportedSyntax.PROFILE, reject("PROFILE RETURN 1").feature());
  }

  @Test
  void unsupportedSyntaxIsTheStableUnsupportedFeatureError() {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> Parser.parseQuery("RETURN 1, 5!"));
    assertEquals("LBJ-parser-unsupported-expressions", failure.diagnosticId());
    assertTrue(
        failure.getMessage().contains("UNARY_OPERATOR at line 1, column 10"), failure.getMessage());
  }
}
