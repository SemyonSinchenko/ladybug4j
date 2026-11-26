package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import org.junit.jupiter.api.Test;

/**
 * Change 129, design D5: an execution times its operators only when its profile was requested, as
 * native times them only under {@code PROFILE}; every other metric is recorded either way.
 */
class OperatorTimingTest {

  private static final String QUERY =
      "MATCH (a:Person)-[:knows]->(b:Person) WHERE b.ID > 0 RETURN a.gender, count(*)";

  @Test
  void onlyAProfiledExecutionTimesItsOperators() {
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase());
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(QUERY);
      QueryProfile profiled = run(connection, statement, true);
      QueryProfile plain = run(connection, statement, false);
      int timed = 0;
      for (Pipeline pipeline : statement.plan().pipelines()) {
        for (PhysicalOperator operator : pipeline.operators()) {
          int id = operator.id();
          long batches = plain.get(QueryProfile.Metric.BATCHES, id);
          assertEquals(
              profiled.get(QueryProfile.Metric.BATCHES, id), batches, operator.type() + " batches");
          assertEquals(
              profiled.get(QueryProfile.Metric.OUTPUT_ROWS, id),
              plain.get(QueryProfile.Metric.OUTPUT_ROWS, id),
              operator.type() + " output rows");
          // A sink times its whole run once per worker, profiled or not.
          if (operator != pipeline.sink()) {
            if (batches > 0) {
              assertTrue(
                  profiled.get(QueryProfile.Metric.TIME_NANOS, id) > 0, operator.type() + " timed");
              timed++;
            }
            assertEquals(
                0, plain.get(QueryProfile.Metric.TIME_NANOS, id), operator.type() + " untimed");
          }
        }
      }
      assertTrue(timed > 2, timed + " timed operators");
    }
  }

  private static QueryProfile run(
      Connection connection, PreparedStatement statement, boolean profile) {
    try (QueryResults.Rows result =
        QueryResults.materialize(connection.execute(statement, QueryParameters.empty(), profile))) {
      return result.profile();
    }
  }
}
