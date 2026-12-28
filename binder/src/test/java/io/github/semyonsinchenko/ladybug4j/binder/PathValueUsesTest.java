package io.github.semyonsinchenko.ladybug4j.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Which parts of path and recursive relationship values a parsed statement reads. */
class PathValueUsesTest {

  private static PathValueUses.Parts parts(String query, String variable) {
    RegularQuery parsed = (RegularQuery) Parser.parseQuery(query).getFirst();
    return PathValueUses.of(
            parsed, name -> Set.of("COUNT", "COUNT_STAR", "COLLECT", "SUM").contains(name))
        .parts(variable);
  }

  private static void assertParts(
      String query, String variable, Set<String> nodeProperties, Set<String> relProperties) {
    PathValueUses.Parts parts = parts(query, variable);
    assertFalse(parts.whole(), query);
    assertEquals(nodeProperties, parts.nodeProperties(), query);
    assertEquals(relProperties, parts.relProperties(), query);
  }

  @Test
  void partReadsNameTheirProperties() {
    assertParts(
        "MATCH p = (a)-[:T*1..3]->(b) WHERE all(i IN range(1, length(p) - 1)"
            + " WHERE properties(rels(p), 'ts')[i + 1] > properties(rels(p), 'ts')[i])"
            + " RETURN a.id",
        "p",
        Set.of(),
        Set.of("TS"));
    assertParts(
        "MATCH p = (a)-[:T*1..3]->(b) WITH p, properties(nodes(p), 'id') AS ids"
            + " RETURN ids, length(p), properties(rels(p), 'w'), id(nodes(p)[2]), size(rels(p))",
        "p",
        Set.of("ID"),
        Set.of("W"));
    assertParts(
        "OPTIONAL MATCH p = (a)-[:T* SHORTEST 1..3]->(b)"
            + " RETURN CASE WHEN p IS NULL THEN -1 ELSE length(p) END",
        "p",
        Set.of(),
        Set.of());
    assertParts(
        "MATCH (a)-[e:T*1..2]->(b) RETURN length(e), e IS NOT NULL", "e", Set.of(), Set.of());
  }

  @Test
  void wholeReadsKeepTheValue() {
    for (String query :
        new String[] {
          "MATCH p = (a)-[:T*1..3]->(b) RETURN p",
          "MATCH p = (a)-[:T*1..3]->(b) RETURN nodes(p)",
          "MATCH p = (a)-[:T*1..3]->(b) RETURN [x IN rels(p) | x.w]",
          "MATCH p = (a)-[:T*1..3]->(b) WITH DISTINCT p RETURN length(p)",
          "MATCH p = (a)-[:T*1..3]->(b) WITH p, count(*) AS c RETURN length(p)",
          "MATCH p = (a)-[:T*1..3]->(b) WITH p AS q RETURN length(q)",
          "MATCH p = (a)-[:T*1..3]->(b) RETURN *",
          "MATCH p = (a)-[:T*1..3]->(b) RETURN properties(rels(p), $key)",
          "MATCH p = (a)-[:T*1..3]->(b) RETURN length(p) ORDER BY p",
        }) {
      assertTrue(parts(query, "p").whole(), query);
    }
  }

  @Test
  void aCarryingWithStarAndAnUnreadVariableKeepParts() {
    assertParts("MATCH p = (a)-[:T*1..3]->(b) WITH * RETURN length(p)", "p", Set.of(), Set.of());
    assertParts("MATCH (a)-[:T*1..3]->(b) RETURN b", "p", Set.of(), Set.of());
    assertParts("MATCH (a)-[:T*1..3]->(b) RETURN b", "", Set.of(), Set.of());
  }
}
