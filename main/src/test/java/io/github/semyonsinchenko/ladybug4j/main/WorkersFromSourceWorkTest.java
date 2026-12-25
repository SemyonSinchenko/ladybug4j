package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * A pipeline whose source reports its exact work runs {@code ceil(work / rowsPerWorker)} workers,
 * capped by the threads, and a pipeline that may expand counts {@code rowsPerWorker / 128} per
 * worker and splits a source with fewer morsels than workers. The counted sources other than the
 * node scan: the hash-aggregate scan (the rows of its partitions) and the one-chunk
 * accumulated-table scan (its rows).
 */
class WorkersFromSourceWorkTest {

  private static final int THREADS = 4;

  /** The workers of every pipeline whose source is of class {@code sourceClass}, and the rows. */
  private record Run(List<Integer> workers, long rows) {}

  private static final InMemoryStorage STORAGE = BenchmarkData.standard();

  private static Run run(String query, String sourceClass, int rowsPerWorker) {
    return run(query, sourceClass, ExecutionOptions.withThreads(THREADS), rowsPerWorker, false)
        .run();
  }

  /**
   * A run, its rows sorted by their text, the morsels its sources of the class handed out, and the
   * rows each of those sources dropped by a semi mask.
   */
  private record Sliced(
      Run run, List<String> sortedRows, List<Long> morsels, List<Long> maskFiltered) {}

  private static Sliced run(
      String query,
      String sourceClass,
      ExecutionOptions options,
      int rowsPerWorker,
      boolean expandingOnly) {
    ExecutionOptions execution = options.withRowsPerWorker(rowsPerWorker);
    PhysicalPlan plan = InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), query);
    QueryProfile[] profile = new QueryProfile[1];
    List<List<Object>> result =
        InMemoryQueries.execute(STORAGE, plan, execution, run -> profile[0] = run);
    List<Integer> workers = new ArrayList<>();
    List<Long> morsels = new ArrayList<>();
    List<Long> maskFiltered = new ArrayList<>();
    for (Pipeline pipeline : plan.pipelines()) {
      if (pipeline.source().getClass().getSimpleName().equals(sourceClass)
          && (!expandingOnly || pipeline.expands())) {
        workers.add(profile[0].pipelineWorkers(pipeline.id()));
        morsels.add(profile[0].get(QueryProfile.Metric.MORSELS, pipeline.source().id()));
        maskFiltered.add(
            profile[0].get(QueryProfile.Metric.MASK_ROWS_FILTERED, pipeline.source().id()));
      }
    }
    List<String> sorted = new ArrayList<>();
    for (List<Object> row : result) {
      sorted.add(row.toString());
    }
    sorted.sort(null);
    return new Sliced(new Run(workers, result.size()), sorted, morsels, maskFiltered);
  }

  @Test
  void anExpandingPipelineCountsAHundredTwentyEighthOfTheRowsPerWorker() {
    int persons = BenchmarkData.NODE_COUNTS.get("Person");
    // A worker per 100 source rows of an expanding pipeline, per 12,800 of any other.
    int rowsPerWorker = 12_800;
    assertTrue(persons > 200 && persons <= 300, persons + " persons");
    Run scan = run("MATCH (a:Person) RETURN a.ID", "ScanNodeTable", rowsPerWorker);
    assertEquals(List.of(1), scan.workers(), "a scan alone counts the rows per worker");
    Run extend =
        run("MATCH (a:Person)-[:knows]->(b:Person) RETURN b.ID", "ScanNodeTable", rowsPerWorker);
    assertEquals(List.of(3), extend.workers(), "an extend counts a 128th of them");
  }

  @Test
  void aSmallNodeScanThatFansOutIsSlicedAcrossItsWorkers() {
    int persons = BenchmarkData.NODE_COUNTS.get("Person");
    String query = "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID";
    // Workers of 100 source rows, slices of at least 50: one aligned range, so slices of it.
    Sliced sliced =
        run(query, "ScanNodeTable", ExecutionOptions.withThreads(THREADS), 12_800, true);
    assertEquals(List.of(3), sliced.run().workers());
    long slices = Math.min(3L * 4, persons / 50);
    assertEquals(List.of(slices), sliced.morsels(), "slices of the one range");
    Sliced serial = run(query, "ScanNodeTable", ExecutionOptions.withThreads(1), 12_800, true);
    assertEquals(List.of(1L), serial.morsels(), "one worker keeps the range whole");
    assertEquals(serial.sortedRows(), sliced.sortedRows(), "every row in exactly one slice");
  }

  @Test
  void aSemiMaskedSlicedScanKeepsEveryMaskedRowOnce() {
    String query =
        "MATCH (a:Person)-[:knows]->(b:Person) WHERE b.ID < 1000040 "
            + "MATCH (b)-[:knows]->(c:Person) RETURN a.ID, b.ID, c.ID";
    Sliced sliced = run(query, "ScanNodeTable", ExecutionOptions.withThreads(THREADS), 1_280, true);
    Sliced serial = run(query, "ScanNodeTable", ExecutionOptions.withThreads(1), 1_280, true);
    assertTrue(sliced.run().rows() > 0, "rows");
    assertEquals(serial.sortedRows(), sliced.sortedRows());
  }

  @Test
  void aSemiMaskedScanSlicesByItsMaskedRows() {
    // The mask keeps the persons who know one of the first five: far fewer than the 250 rows, too
    // few for two slices, so the one range stays whole and runs one of the three workers.
    String query =
        "MATCH (b:Person) WHERE b.ID < 1000005 MATCH (a:Person)-[:knows]->(b) "
            + "MATCH (a)-[:knows]->(c:Person) RETURN a.ID, c.ID";
    Sliced masked =
        run(query, "ScanNodeTable", ExecutionOptions.withThreads(THREADS), 12_800, true);
    Sliced serial = run(query, "ScanNodeTable", ExecutionOptions.withThreads(1), 12_800, true);
    assertEquals(serial.sortedRows(), masked.sortedRows());
    int scan = maskedScan(masked);
    assertEquals(1L, masked.morsels().get(scan), masked.morsels() + " morsels");
    assertEquals(1, masked.run().workers().get(scan), masked.run().workers() + " workers");
  }

  private static int maskedScan(Sliced run) {
    int scan = 0;
    while (scan < run.maskFiltered().size() && run.maskFiltered().get(scan) == 0) {
      scan++;
    }
    assertTrue(scan < run.maskFiltered().size(), run.maskFiltered() + " rows masked out");
    return scan;
  }

  @Test
  void aScanWithASampledPredicateIsNotSlicedAndRunsAWorkerPerRange() {
    // The predicate keeps about three quarters of the persons and stays sampled (the scan decodes
    // another column): a worker's sampling stops applying it from its second batch on, so what
    // sliced scans emitted would depend on scheduling.
    String query =
        "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID >= 1000060 "
            + "RETURN a.ID, a.firstName, b.ID";
    String explain = InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), query).explain();
    assertTrue(explain.contains("scanPredicates=["), explain);
    Sliced parallel =
        run(query, "ScanNodeTable", ExecutionOptions.withThreads(THREADS), 1_280, true);
    Sliced serial = run(query, "ScanNodeTable", ExecutionOptions.withThreads(1), 1_280, true);
    assertEquals(List.of(1L), parallel.morsels(), "the one range stays whole");
    assertEquals(List.of(1), parallel.run().workers(), "no more workers than morsels");
    assertTrue(serial.run().rows() > 0, "rows");
    assertEquals(serial.sortedRows(), parallel.sortedRows());
  }

  @Test
  void aScanWithAnOwnedPredicateFiltersEachRowInOneSliceOnly() {
    // `a.ID <> x` reads the only column the scan decodes, so the scan owns it and applies it to
    // every batch. Each slice evaluates it at its own rows only: the rows dropped by the predicate
    // are the same with one worker and with sliced ranges.
    String query =
        "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID <> 1000007 AND a.ID <> 1000100 "
            + "RETURN a.ID, b.ID";
    String explain = InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), query).explain();
    assertTrue(
        explain.contains("predicates=[AND(NOT_EQUALS(a.ID")
            || explain.contains("predicates=[NOT_EQUALS(a.ID"),
        explain);
    assertFalse(explain.contains("scanPredicates="), explain);
    QueryProfile serialProfile = profile(query, 1);
    Sliced serial = run(query, "ScanNodeTable", ExecutionOptions.withThreads(1), 1_280, true);
    for (int threads : new int[] {3, 8}) {
      Sliced parallel =
          run(query, "ScanNodeTable", ExecutionOptions.withThreads(threads), 1_280, true);
      assertTrue(parallel.morsels().getFirst() > 1, parallel.morsels() + " morsels");
      assertEquals(serial.sortedRows(), parallel.sortedRows(), threads + " threads");
      assertEquals(
          droppedByPredicates(serialProfile, query),
          droppedByPredicates(profile(query, threads), query),
          threads + " threads: rows dropped by the owned predicate");
    }
  }

  private static QueryProfile profile(String query, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), query);
    QueryProfile[] profile = new QueryProfile[1];
    InMemoryQueries.execute(
        STORAGE,
        plan,
        ExecutionOptions.withThreads(threads).withRowsPerWorker(1_280),
        run -> profile[0] = run);
    return profile[0];
  }

  private static long droppedByPredicates(QueryProfile profile, String query) {
    PhysicalPlan plan = InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), query);
    long dropped = 0;
    for (Pipeline pipeline : plan.pipelines()) {
      if (pipeline.source().getClass().getSimpleName().equals("ScanNodeTable")) {
        dropped += profile.get(QueryProfile.Metric.PREDICATE_ROWS_DROPPED, pipeline.source().id());
      }
    }
    assertTrue(dropped > 0, "the predicate dropped rows");
    return dropped;
  }

  @Test
  void aSmallAccumulatedTableThatFansOutIsSplitIntoSmallerRanges() {
    String query = "OPTIONAL MATCH (a:Person) WITH a MATCH (a)-[:knows]->(b:Person) RETURN b.ID";
    Sliced sliced =
        run(query, "FactorizedTableScan", ExecutionOptions.withThreads(THREADS), 12_800, true);
    Sliced serial =
        run(query, "FactorizedTableScan", ExecutionOptions.withThreads(1), 12_800, true);
    assertEquals(serial.sortedRows(), sliced.sortedRows());
    assertEquals(1, sliced.morsels().size(), "one expanding accumulated-table scan");
    assertTrue(sliced.morsels().getFirst() > 1, sliced.morsels() + " ranges");
  }

  @Test
  void aHashAggregateScanRunsTheWorkersOfItsGroups() {
    // A source that does not fan out: one worker holds the groups, which are the scan's work.
    String query = "MATCH (a:Person) RETURN a.gender, count(*)";
    Run perRow = run(query, "HashAggregateScan", 1);
    assertEquals(1, perRow.workers().size(), "one aggregate scan");
    assertTrue(perRow.rows() > 1 && perRow.rows() < THREADS, perRow.rows() + " groups");
    assertEquals(List.of((int) perRow.rows()), perRow.workers(), "one worker per group row");
    Run defaults = run(query, "HashAggregateScan", ExecutionOptions.DEFAULT_ROWS_PER_WORKER);
    assertEquals(List.of(1), defaults.workers(), "fewer groups than one worker's rows");
  }

  @Test
  void aDistinctAggregateScanCountsItsDistinctRows() {
    String plain = "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.gender, count(b.ID)";
    String distinct = "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.gender, count(DISTINCT b.ID)";
    Run groups = run(plain, "HashAggregateScan", 8);
    assertTrue(groups.rows() < 8, groups.rows() + " groups");
    assertEquals(List.of(1), groups.workers(), "fewer groups than one worker's rows");
    Run distinctRows = run(distinct, "HashAggregateScan", 8);
    assertEquals(groups.rows(), distinctRows.rows(), "the same groups");
    assertEquals(List.of(THREADS), distinctRows.workers(), "the distinct rows are the scan's work");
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
