package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A node scan that owns its predicates does not decode, at the rows that pass, a property only
 * those predicates read; a property an operator above reads, or that stays in scope where every
 * column in scope may be copied, is decoded as before. Each query's rows equal those of a reference
 * that also returns the property (so the scan decodes it), with that last column dropped, in every
 * code generation mode at one and four workers.
 */
class PredicateOnlyColumnsTest {

  @Test
  @Timeout(300)
  void aPropertyOnlyThePredicatesReadIsNotDecoded() {
    String where = "MATCH (n:Person) WHERE n.firstName STARTS WITH 'A'";
    // Unselective and beside another decoded column, the predicate is sampled, not owned.
    assertPredicateOnly(where + " RETURN n.ID", "alias=n", false);
    assertSameRows(where + " RETURN n.ID", where + " RETURN n.ID, n.firstName");
    assertPredicateOnly(where + " RETURN count(*)", "alias=n", true);
    assertSameRows(where + " RETURN count(*)", where + " RETURN count(*), min(n.firstName)");
  }

  @Test
  @Timeout(300)
  void nullTestsOfEveryLayoutAreScanPredicates() {
    for (String property : List.of("firstName", "birthday", "ID")) {
      String where = "MATCH (n:Person) WHERE n." + property + " IS NOT NULL";
      assertPredicateOnly(where + " RETURN count(*)", "alias=n", true);
      assertSameRows(
          where + " RETURN count(*)", where + " RETURN count(*), min(n." + property + ")");
      String isNull = "MATCH (n:Person) WHERE n." + property + " IS NULL";
      assertSameRows(
          isNull + " RETURN count(*)", isNull + " RETURN count(*), min(n." + property + ")");
    }
  }

  /**
   * Null tests of list, array, struct, map and union columns are owned scan predicates read from
   * the null chunks alone; their counts equal the null and non-null counts a projection of the same
   * test reports.
   */
  @Test
  @Timeout(300)
  void nullTestsOfNestedColumnsReadTheirNullChunks() {
    nestedNullCounts(
        "node-scan/scan-list-db/scan-list-db",
        "L",
        List.of("li", "ls", "lb", "ld", "lll", "a2", "as2", "la", "al", "li32"));
    nestedNullCounts(
        "node-scan/scan-struct-db/scan-struct-db",
        "S",
        List.of("st", "ns", "los", "aos", "mp", "mpl", "u", "u2", "strs", "u3"));
  }

  private static void nestedNullCounts(String fixture, String table, List<String> columns) {
    try (Database db =
            CodegenModesTest.open(NativeFixtures.path(fixture), CodegenOptions.defaults());
        Connection connection = db.connect()) {
      for (String column : columns) {
        String property = "n." + column;
        java.util.Map<String, String> byTest = new java.util.HashMap<>();
        byTest.put("true", "0");
        byTest.put("false", "0");
        for (String row :
            CodegenModesTest.run(
                    connection,
                    connection.prepare(
                        "MATCH (n:" + table + ") RETURN " + property + " IS NULL, count(*)"))
                .rows()) {
          byTest.put(row.substring(0, row.indexOf('|')), row.substring(row.indexOf('|') + 1));
        }
        for (boolean nulls : new boolean[] {true, false}) {
          String query =
              "MATCH (n:"
                  + table
                  + ") WHERE "
                  + property
                  + (nulls ? " IS NULL" : " IS NOT NULL")
                  + " RETURN count(*)";
          PreparedStatement statement = connection.prepare(query);
          String explain = statement.explain();
          assertFalse(explain.contains("FILTER"), query + "\n" + explain);
          assertTrue(explain.contains("predicates=[IS_"), query + "\n" + explain);
          assertEquals(
              List.of(byTest.get(String.valueOf(nulls))),
              CodegenModesTest.run(connection, statement).rows(),
              query);
        }
      }
    }
  }

  @Test
  @Timeout(300)
  void aPropertyCarriedThroughAnExtendIsNotDecoded() {
    String where = "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.firstName < 'M'";
    assertSameRows(where + " RETURN a.ID, b.ID", where + " RETURN a.ID, b.ID, a.firstName");
  }

  @Test
  @Timeout(300)
  void aPropertyReadAboveIsDecoded() {
    String query =
        "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.firstName < 'M' RETURN b.ID, a.firstName";
    assertPredicateOnly(query, "alias=a", false);
    assertSameRows(
        query,
        "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.firstName < 'M'"
            + " RETURN b.ID, a.firstName, a.ID");
    String carried =
        "MATCH (n:Person) WHERE n.firstName < 'M' WITH n WHERE n.firstName <> 'Ann' RETURN n.ID";
    assertSameRows(
        carried,
        "MATCH (n:Person) WHERE n.firstName < 'M' WITH n WHERE n.firstName <> 'Ann'"
            + " RETURN n.ID, n.firstName");
  }

  @Test
  @Timeout(300)
  void aBuildSidePropertyIsNotDecoded() {
    String where = "MATCH (a:Person)-[:knows]->(b:Person) WHERE b.firstName < 'M'";
    assertSameRows(where + " RETURN a.ID", where + " RETURN a.ID, b.firstName");
    assertSameRows(where + " RETURN count(*)", where + " RETURN count(*), min(b.firstName)");
  }

  @Test
  @Timeout(300)
  void aRelationshipPropertyOnlyTheExtendsPredicatesReadIsNotDecoded() {
    String where = "MATCH (a:Person)-[k:knows]->(b:Person) WHERE k.creationDate % 7 = 0";
    assertPredicateOnly(where + " RETURN count(*)", "SCAN_REL_TABLE", true);
    assertSameRows(where + " RETURN count(*)", where + " RETURN count(*), min(k.creationDate)");
    assertSameRows(where + " RETURN a.ID, b.ID", where + " RETURN a.ID, b.ID, k.creationDate");
    String nullTest = "MATCH (a:Person)-[k:knows]->(b:Person) WHERE k.creationDate IS NOT NULL";
    assertSameRows(
        nullTest + " RETURN count(*)", nullTest + " RETURN count(*), min(k.creationDate)");
  }

  /**
   * Whether the explain line of the node scan with {@code alias}, or the line containing {@code
   * alias} (an operator name), lists predicate-only slots.
   */
  private static void assertPredicateOnly(String query, String alias, boolean expected) {
    try (Database db = CodegenModesTest.open(database(), CodegenOptions.defaults());
        Connection connection = db.connect()) {
      String explain = connection.prepare(query).explain();
      boolean found = false;
      for (String line : explain.split("\n")) {
        found |=
            (line.contains("SCAN_NODE_TABLE") && line.contains(alias + " ") || line.contains(alias))
                && line.contains("predicateOnly=");
      }
      if (expected) {
        assertTrue(found, query + "\n" + explain);
      } else {
        assertFalse(found, query + "\n" + explain);
      }
    }
  }

  /** {@code query}'s rows equal {@code reference}'s with its last column dropped. */
  private static void assertSameRows(String query, String reference) {
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER)) {
      for (int threads : new int[] {1, 4}) {
        try (Database db =
                CodegenModesTest.openMidScale(
                    database(), CodegenOptions.defaults().withMode(mode), threads);
            Connection connection = db.connect()) {
          List<String> rows = CodegenModesTest.run(connection, connection.prepare(query)).rows();
          List<String> expected = new ArrayList<>();
          for (String row :
              CodegenModesTest.run(connection, connection.prepare(reference)).rows()) {
            expected.add(row.substring(0, row.lastIndexOf('|')));
          }
          expected.sort(null);
          assertEquals(expected, rows, query + " in " + mode + " at " + threads);
        }
      }
    }
  }

  private static Path database() {
    return NativeFixtures.midScaleDatabase();
  }
}
