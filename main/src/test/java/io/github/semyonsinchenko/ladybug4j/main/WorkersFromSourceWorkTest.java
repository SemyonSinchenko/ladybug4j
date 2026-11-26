package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.main.testing.BenchmarkData;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 128, design D1: a pipeline whose source reports its exact work runs {@code ceil(work /
 * rowsPerWorker)} workers, capped by the threads. The counted sources other than the node scan: the
 * hash-aggregate scan (the rows of its partitions) and the one-chunk accumulated-table scan (its
 * rows).
 */
class WorkersFromSourceWorkTest {

  private static final int THREADS = 4;

  /** The workers of every pipeline whose source is of class {@code sourceClass}, and the rows. */
  private record Run(List<Integer> workers, long rows) {}

  private static final InMemoryStorage STORAGE = BenchmarkData.standard();

  private static Run run(String query, String sourceClass, int rowsPerWorker) {
    ExecutionOptions execution =
        ExecutionOptions.withThreads(THREADS).withRowsPerWorker(rowsPerWorker);
    PhysicalPlan plan = InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), query);
    QueryProfile[] profile = new QueryProfile[1];
    long rows = InMemoryQueries.execute(STORAGE, plan, execution, run -> profile[0] = run).size();
    List<Integer> workers = new ArrayList<>();
    for (Pipeline pipeline : plan.pipelines()) {
      if (pipeline.source().getClass().getSimpleName().equals(sourceClass)) {
        workers.add(profile[0].pipelineWorkers(pipeline.id()));
      }
    }
    return new Run(workers, rows);
  }

  @Test
  void aHashAggregateScanRunsTheWorkersOfItsGroups() {
    String query = "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.gender, count(*)";
    Run perRow = run(query, "HashAggregateScan", 1);
    assertEquals(1, perRow.workers().size(), "one aggregate scan");
    assertTrue(perRow.rows() > 1 && perRow.rows() < THREADS, perRow.rows() + " groups");
    assertEquals(List.of((int) perRow.rows()), perRow.workers(), "one worker per group row");
    Run defaults = run(query, "HashAggregateScan", ExecutionOptions.DEFAULT_ROWS_PER_WORKER);
    assertEquals(List.of(1), defaults.workers(), "fewer groups than one worker's rows");
  }

  @Test
  void anAccumulatedTableScanRunsTheWorkersOfItsRows() {
    String query = "OPTIONAL MATCH (a:Person) RETURN a.ID";
    Run perRow = run(query, "FactorizedTableScan", 1);
    assertEquals(1, perRow.workers().size(), "one accumulated-table scan");
    assertTrue(perRow.rows() >= THREADS, perRow.rows() + " rows");
    assertEquals(List.of(THREADS), perRow.workers(), "capped by the threads");
    Run defaults = run(query, "FactorizedTableScan", ExecutionOptions.DEFAULT_ROWS_PER_WORKER);
    assertEquals(List.of(1), defaults.workers(), "fewer rows than one worker's");
  }
}
