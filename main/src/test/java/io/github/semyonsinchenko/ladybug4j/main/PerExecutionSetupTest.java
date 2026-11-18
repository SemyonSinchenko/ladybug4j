package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scenarios "Same lookup at two scales" and "Wider scan" (change 135.5). The same one-row
 * primary-key lookup with one hop and string outputs, which claims the same morsels at both scales,
 * creates the same number of memory owners per execution over the 250-person benchmark-small
 * fixture and the 300 000-person mid-scale fixture. Thread hand-offs are operating-system context
 * switches, which a unit test cannot count deterministically; the benchmark runner reports them per
 * execution ({@code contextSwitchesPerExecution}). The same scan over 250 and over 300 000 persons
 * grows its owners per execution no faster than the morsels it claims.
 */
class PerExecutionSetupTest {

  private static final int WARMUP = 50;

  private record Setup(long owners, long morsels) {}

  @Test
  @Timeout(300)
  void aLookupCreatesTheSameOwnersAtTwoScales() {
    Setup small =
        setup(
            TestDatabases.benchmark(),
            "MATCH (a:Person)-[:knows]->(b:Person) WITH a, count(*) AS n WHERE n = 1"
                + " RETURN a.ID ORDER BY a.ID LIMIT 1",
            "MATCH (a:Person {ID: %d})-[:knows]->(b:Person) RETURN b.firstName, b.lastName");
    Setup large =
        setup(
            BinderFixtures.repositoryRoot().resolve("fixtures/native-v49/mid-scale/mid-scale-db"),
            "MATCH (a:Person)-[:KNOWS]->(b:Person) WITH a, count(*) AS n WHERE n = 1"
                + " RETURN a.id ORDER BY a.id LIMIT 1",
            "MATCH (a:Person {id: %d})-[:KNOWS]->(b:Person) RETURN b.firstName, b.lastName");
    assertEquals(small.morsels(), large.morsels(), "both executions claim the same morsels");
    assertEquals(small.owners(), large.owners(), "owners per execution");
  }

  @Test
  @Timeout(300)
  void aWiderScanGrowsItsOwnersNoFasterThanItsMorsels() {
    Setup narrow = scan(TestDatabases.benchmark());
    Setup wide =
        scan(BinderFixtures.repositoryRoot().resolve("fixtures/native-v49/mid-scale/mid-scale-db"));
    assertTrue(
        wide.morsels() > narrow.morsels(),
        "the wider scan claims more morsels: " + narrow + " -> " + wide);
    assertTrue(
        (double) wide.owners() / narrow.owners() <= (double) wide.morsels() / narrow.morsels(),
        "owners " + narrow + " -> " + wide);
  }

  /** The owners and morsels of one warm execution of a count over every person. */
  private static Setup scan(Path database) {
    DatabaseOptions options = TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20));
    try (Database db = Database.open(database, options);
        Connection connection = db.connect()) {
      PreparedStatement statement =
          connection.prepare("MATCH (p:Person) RETURN count(p.firstName)");
      Setup setup = null;
      for (int i = 0; i <= WARMUP / 5; i++) {
        try (QueryResult result = connection.execute(statement)) {
          for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
            batch.close();
          }
          assertTrue(result.awaitProductionEnded(Duration.ofSeconds(30).toNanos()));
          QueryProfile profile = result.profile();
          setup =
              new Setup(
                  profile.executionMemory().ownersAllocated(),
                  profile.total(QueryProfile.Metric.MORSELS));
        }
      }
      return setup;
    }
  }

  /**
   * The owners and morsels of one warm execution of the lookup of the key {@code keyQuery} finds.
   */
  private static Setup setup(Path database, String keyQuery, String lookup) {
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
      Setup setup = null;
      for (int i = 0; i <= WARMUP; i++) {
        try (QueryResult result = connection.execute(statement)) {
          long rows = 0;
          for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
            rows += batch.rowCount();
            batch.close();
          }
          assertEquals(1, rows, lookup);
          assertTrue(result.awaitProductionEnded(Duration.ofSeconds(30).toNanos()));
          QueryProfile profile = result.profile();
          setup =
              new Setup(
                  profile.executionMemory().ownersAllocated(),
                  profile.total(QueryProfile.Metric.MORSELS));
        }
      }
      return setup;
    }
  }
}
