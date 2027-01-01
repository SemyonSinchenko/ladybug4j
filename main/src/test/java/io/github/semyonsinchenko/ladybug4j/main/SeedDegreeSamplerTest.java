package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeSlot;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.SeedDegrees;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Seed degrees of the optimizer fixture database: the nodes an equality filter with a literal
 * matches and their summed degrees, collected only with {@code DegreeMomentEstimates} on, against
 * the counts the same database's queries return.
 */
@Timeout(300)
class SeedDegreeSamplerTest {

  @Test
  void anEqualityFilterSeedsItsNodesAndTheirDegreesUnderMoments() {
    OptimizerRules moments = OptimizerRules.none().withOptIn("DegreeMomentEstimates");
    try (Database database =
            Database.open(
                NativeFixtures.optimizerDatabaseFile(),
                DatabaseOptions.defaults().withOptimizerRules(moments));
        Connection connection = database.connect()) {
      String name =
          firstString(
              connection,
              "MATCH (p:Person) RETURN p.firstName, count(*) AS n"
                  + " ORDER BY n DESC, p.firstName LIMIT 1");
      long persons =
          firstLong(
              connection, "MATCH (p:Person) WHERE p.firstName = '" + name + "' RETURN count(*)");
      assertTrue(persons >= 1 && persons <= 64, "a name the sampler covers: " + persons);
      long friendships =
          firstLong(
              connection,
              "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.firstName = '"
                  + name
                  + "' RETURN count(*)");
      long knows = database.catalog().catalog().tableByName("knows").oid().value();

      Map<String, SeedDegrees> seeds =
          connection
              .prepare(
                  "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.firstName = '"
                      + name
                      + "' RETURN count(*)")
              .newest()
              .statistics()
              .seedDegrees();
      assertEquals(1, seeds.size(), seeds.toString());
      SeedDegrees seed = seeds.values().iterator().next();
      assertTrue(seed.nodeId().endsWith("_a._ID"), seed.nodeId());
      assertEquals(persons, seed.nodes());
      assertEquals(1, seed.predicates().size());
      assertEquals(friendships, seed.degreeSums().get(new DegreeSlot(knows, ExtendDirection.FWD)));
    }
    try (Database database = Database.open(NativeFixtures.optimizerDatabaseFile());
        Connection connection = database.connect()) {
      assertEquals(
          Map.of(),
          connection
              .prepare("MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID = 0 RETURN count(*)")
              .newest()
              .statistics()
              .seedDegrees(),
          "off without the rule");
    }
  }

  private static String firstString(Connection connection, String query) {
    try (QueryResult result = connection.query(query);
        ResultBatch batch = result.next()) {
      return batch.getString(0, 0);
    }
  }

  private static long firstLong(Connection connection, String query) {
    try (QueryResult result = connection.query(query);
        ResultBatch batch = result.next()) {
      return batch.getLong(0, 0);
    }
  }
}
