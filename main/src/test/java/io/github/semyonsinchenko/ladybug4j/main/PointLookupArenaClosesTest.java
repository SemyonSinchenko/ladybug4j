package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.RegionFallback;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scenario "One-row lookup at two scales" (change 135.4): the same primary-key lookup shape, with
 * string outputs and one hop, closes only the execution region's shared arena over the 250-person
 * benchmark-small fixture and over the 300 000-person mid-scale fixture. Before change 135.4 every
 * string vector that received data took an owner arena of its own, because its data region starts
 * empty and its first allocation counted as growth; that count follows the plan, so it was equal at
 * both scales too, and only the bound of one catches it.
 */
class PointLookupArenaClosesTest {

  private static final int WARMUP = 50;

  private static Path midScale() {
    return BinderFixtures.repositoryRoot().resolve("fixtures/native-v49/mid-scale/mid-scale-db");
  }

  @Test
  @Timeout(300)
  void aLookupClosesTheSameArenasAtTwoScales() {
    long small =
        arenaCloses(
            TestDatabases.benchmark(),
            "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 1",
            "MATCH (p:Person {ID: %d}) RETURN p.firstName, p.lastName");
    long large =
        arenaCloses(
            midScale(),
            "MATCH (p:Person) RETURN p.id ORDER BY p.id LIMIT 1",
            "MATCH (p:Person {id: %d}) RETURN p.firstName, p.lastName");
    assertEquals(small, large, "arena closes per execution");
    assertEquals(1, large, "only the execution region's arena closes");
  }

  @Test
  @Timeout(300)
  void aLookupWithOneHopClosesTheSameArenasAtTwoScales() {
    long small =
        arenaCloses(
            TestDatabases.benchmark(),
            "MATCH (a:Person)-[:knows]->(b:Person) WITH a, count(*) AS n WHERE n = 1"
                + " RETURN a.ID ORDER BY a.ID LIMIT 1",
            "MATCH (a:Person {ID: %d})-[:knows]->(b:Person) RETURN b.firstName, b.lastName");
    long large =
        arenaCloses(
            midScale(),
            "MATCH (a:Person)-[:KNOWS]->(b:Person) WITH a, count(*) AS n WHERE n = 1"
                + " RETURN a.id ORDER BY a.id LIMIT 1",
            "MATCH (a:Person {id: %d})-[:KNOWS]->(b:Person) RETURN b.firstName, b.lastName");
    assertEquals(small, large, "arena closes per execution");
    assertEquals(1, large, "only the execution region's arena closes");
  }

  /**
   * The shared arenas one warm execution of the lookup of the key {@code keyQuery} finds closes;
   * asserts the lookup returns one row and that no grown buffer left the region.
   */
  private static long arenaCloses(Path database, String keyQuery, String lookup) {
    DatabaseOptions options = TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20));
    try (Database db = Database.open(database, options);
        Connection connection = db.connect()) {
      long key;
      try (QueryResults.Rows keys = QueryResults.materialize(connection.query(keyQuery))) {
        List<Object[]> rows = keys.rows();
        assertEquals(1, rows.size(), keyQuery);
        key = ((Number) rows.get(0)[0]).longValue();
      }
      PreparedStatement statement = connection.prepare(String.format(lookup, key));
      QueryProfile.ExecutionMemory memory = null;
      for (int i = 0; i <= WARMUP; i++) {
        try (QueryResult result = connection.execute(statement)) {
          long rows = 0;
          for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
            rows += batch.rowCount();
            batch.close();
          }
          assertEquals(1, rows, lookup);
          assertTrue(result.awaitProductionEnded(Duration.ofSeconds(30).toNanos()));
          memory = result.profile().executionMemory();
        }
      }
      assertEquals(0, memory.region().fallbacks(RegionFallback.GROWTH), lookup);
      assertEquals(memory.arenasCreated(), memory.arenasClosed(), lookup);
      return memory.arenasClosed();
    }
  }
}
