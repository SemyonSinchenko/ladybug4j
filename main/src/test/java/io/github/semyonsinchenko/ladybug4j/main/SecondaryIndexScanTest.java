package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 129.3: an equality between a property with a native ART index and a constant becomes a
 * secondary index scan, as native filter push-down rewrites it, and returns exactly the rows of the
 * scan and filter it replaces. The committed index fixture holds eight first names over its
 * persons, every 37th of them null.
 */
class SecondaryIndexScanTest {

  private static final Path INDEX_DB =
      BinderFixtures.repositoryRoot().resolve("fixtures/native-v49/indexes/index-db");

  @Test
  void anIndexedEqualityScansTheIndexWithTheRowsOfTheFilter() {
    try (Database database = Database.open(INDEX_DB);
        Connection connection = database.connect()) {
      for (String name : List.of("Alice", "Heidi", "Nobody")) {
        String indexed =
            "MATCH (n:Person) WHERE n.firstName = '" + name + "' RETURN n.ID, n.lastName";
        // The negated inequality has the same rows and nulls, but is no equality conjunct.
        String filtered =
            "MATCH (n:Person) WHERE NOT (n.firstName <> '" + name + "') RETURN n.ID, n.lastName";
        PreparedStatement statement = connection.prepare(indexed);
        assertTrue(describes(statement, "index=personFirstName"), name + " uses the index");
        assertFalse(
            describes(connection.prepare(filtered), "index=personFirstName"), "no index for NOT");
        List<List<Object>> rows = rows(connection, statement);
        assertEquals(rows(connection, connection.prepare(filtered)), rows, name);
        assertEquals(name.equals("Nobody"), rows.isEmpty(), name + " rows " + rows.size());
      }
    }
  }

  @Test
  void anUnindexedOrSecondEqualityStaysAFilter() {
    try (Database database = Database.open(INDEX_DB);
        Connection connection = database.connect()) {
      PreparedStatement unindexed =
          connection.prepare("MATCH (n:Chain) WHERE n.label = 'c01' RETURN n.ID");
      assertFalse(describes(unindexed, "SECONDARY"), "Chain.label has no index");
      // Only the first written equality is popped; the other stays a filter, as native's EXPLAIN
      // of both orders on this fixture shows.
      PreparedStatement both =
          connection.prepare(
              "MATCH (n:Person) WHERE n.firstName = 'Alice' AND n.lastName = 'Smith' RETURN n.ID");
      assertTrue(describes(both, "index=personFirstName"));
      assertTrue(describes(both, "FILTER"), "the second equality stays a filter");
      assertEquals(
          rows(
              connection,
              connection.prepare(
                  "MATCH (n:Person) WHERE NOT (n.firstName <> 'Alice') AND n.lastName = 'Smith'"
                      + " RETURN n.ID")),
          rows(connection, both));
      PreparedStatement reversed =
          connection.prepare(
              "MATCH (n:Person) WHERE n.lastName = 'Smith' AND n.firstName = 'Alice' RETURN n.ID");
      assertTrue(describes(reversed, "index=personLastName"), "the first written equality");
    }
  }

  private static boolean describes(PreparedStatement statement, String text) {
    for (Pipeline pipeline : statement.plan().pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if ((operator.type() + " " + operator.describe()).contains(text)) {
          return true;
        }
      }
    }
    return false;
  }

  private static List<List<Object>> rows(Connection connection, PreparedStatement statement) {
    try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
      List<List<Object>> rows = new ArrayList<>();
      for (Object[] row : result.rows()) {
        rows.add(Arrays.asList(row));
      }
      rows.sort((left, right) -> Long.compare((Long) left.get(0), (Long) right.get(0)));
      return rows;
    }
  }
}
