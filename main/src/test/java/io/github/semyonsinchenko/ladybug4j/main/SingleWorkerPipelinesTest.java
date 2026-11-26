package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The measurement seam of change 104.6 (design D2, setting 2): a 4-thread database whose pipelines
 * are capped at one worker runs every pipeline with one worker, where the uncapped database fans
 * out, and returns the same rows.
 */
@Timeout(120)
class SingleWorkerPipelinesTest {

  /** A dependency pipeline and a root pipeline over the committed fixture. */
  private static final String TWO_PIPELINES =
      "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.gender, count(*)";

  /** A scan over every node table: one morsel per table. */
  private static final String ALL_NODES = "MATCH (n) RETURN n.ID";

  private record Run(int maxWorkers, int pipelines, long rows) {}

  private static Run run(String query, boolean capped) {
    // One morsel per worker, so the small fixture fans out without the cap.
    ExecutionOptions execution =
        ExecutionOptions.withThreads(4).withRowsPerWorker(1).withSingleWorkerPipelines(capped);
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                DatabaseOptions.defaults().withExecution(execution));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(query);
      try (QueryResults.Rows result = QueryResults.materialize(connection.execute(statement))) {
        QueryProfile profile = result.profile();
        int maxWorkers = 0;
        for (Pipeline pipeline : statement.plan().pipelines()) {
          maxWorkers = Math.max(maxWorkers, profile.pipelineWorkers(pipeline.id()));
        }
        return new Run(maxWorkers, statement.plan().pipelines().size(), result.rowCount());
      }
    }
  }

  @Test
  void everyPipelineRunsOneWorkerUnderTheCap() {
    for (String query : new String[] {TWO_PIPELINES, ALL_NODES}) {
      Run uncapped = run(query, false);
      Run capped = run(query, true);
      assertTrue(uncapped.maxWorkers() > 1, query + " fans out without the cap");
      assertEquals(1, capped.maxWorkers(), query + " under the cap");
      assertEquals(uncapped.pipelines(), capped.pipelines(), query);
      assertEquals(uncapped.rows(), capped.rows(), query);
    }
  }
}
