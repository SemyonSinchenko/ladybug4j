package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scenario "Cancellation during probe", between probe batches: a path query over an in-memory graph
 * with about a hundred thousand paths is cancelled after its first result batch was taken, while
 * its path-property probe still has batches to process. With 1 and 3 workers the next request fails
 * with the cancellation diagnostic, the probe processes fewer batches than an uncancelled run, and
 * the query's governor, owners and leases return to baseline.
 */
@Timeout(120)
class PathProbeCancellationTest {

  private static final int NODES = 400;
  private static final String QUERY = "MATCH p = (a:N)-[:E*1..3]->(b:N) RETURN p, b.name";
  private static InMemoryTables tables;
  private static InMemoryStorage storage;

  /** Node {@code i} points to {@code i+1 … i+6}, every relationship with an INT64 property. */
  @BeforeAll
  static void createTables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "N",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .rel("E", "N", "N", property("w", LogicalTypeId.INT64))
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[NODES];
    Object[] names = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
      names[i] = "n" + i;
    }
    builder.column("N", "id", ids).column("N", "name", names);
    for (int i = 0; i < NODES; i++) {
      for (int d = 1; d <= 6; d++) {
        builder.edge("E", i, (i + d) % NODES, (long) d);
      }
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  @Test
  void cancellingBetweenProbeBatchesFailsTheNextRequestAndReleasesEverything() {
    PhysicalPlan uncancelled = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), QUERY);
    long allBatches = run(uncancelled, 1, false);
    assertTrue(allBatches > 16, "probe batches of an uncancelled run: " + allBatches);
    for (int threads : new int[] {1, 3}) {
      PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), QUERY);
      long processed = run(plan, threads, true);
      assertTrue(
          processed < allBatches,
          threads + " threads: the probe processed " + processed + " of " + allBatches);
    }
  }

  /**
   * Runs {@code plan}; when {@code cancel}, takes the first result batch, cancels, and checks that
   * the next request fails with the cancellation diagnostic, else drains the stream. Checks that
   * the query's memory returns to baseline and returns the probe batches processed.
   */
  private static long run(PhysicalPlan plan, int threads, boolean cancel) {
    MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("path cancellation", ScopeRole.QUERY);
    ExecutionContext context;
    try (TaskScheduler scheduler = TaskScheduler.create(threads);
        Transaction transaction = storage.transaction()) {
      context =
          ExecutionContext.create(
              transaction,
              governor,
              scope,
              // Pins the default capacity: the counted probe batches are vectors of the default.
              ExecutionOptions.withThreads(threads)
                  .withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY));
      if (cancel) {
        try (ResultBatches.Stream stream = ResultBatches.start(scheduler, plan, context)) {
          ResultBatch first = stream.stream().next();
          assertNotNull(first, threads + " threads: a first batch");
          first.close();
          context.cancel();
          QueryExecutionException failure =
              assertThrows(QueryExecutionException.class, () -> stream.stream().next());
          assertEquals(QueryExecutionException.CANCELLED, failure.diagnosticId(), threads + "");
        }
      } else {
        ResultBatches.execute(scheduler, plan, context).close();
      }
    } finally {
      scope.close();
    }
    assertEquals(0, governor.outstandingBytes(), threads + " threads: native bytes at baseline");
    MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
    assertEquals(0, snapshot.ownersOutstanding(), threads + " threads: owners released");
    assertEquals(0, snapshot.leasesOutstanding(), threads + " threads: leases released");
    governor.close();
    long batches = 0;
    for (int operator = 0; operator < plan.operatorCount(); operator++) {
      if (plan.operator(operator).type() == PhysicalOperatorType.PATH_PROPERTY_PROBE) {
        batches += context.profile().get(QueryProfile.Metric.BATCHES, operator);
      }
    }
    return batches;
  }

  /**
   * Several workers scan the tracking extend's accumulated path elements and the probe's shared
   * tables at once, each through its own nested scratch: three workers return the paths one does.
   */
  @Test
  void threeWorkersReturnThePathsOfOne() {
    String query =
        "MATCH p = (a:N)-[:E*1..3]->(b:N) WHERE all(r IN rels(p) WHERE r.w > 1) RETURN count(*),"
            + " sum(size(nodes(p))), sum(size(properties(nodes(p), 'name')))";
    List<List<Object>> one = execute(query, 1);
    for (int round = 0; round < 3; round++) {
      assertEquals(one, execute(query, 3), "round " + round);
    }
  }

  private static List<List<Object>> execute(String query, int threads) {
    return InMemoryQueries.execute(
        storage,
        InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query),
        ExecutionOptions.withThreads(threads).withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY));
  }
}
