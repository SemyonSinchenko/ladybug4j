package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scenario "Short query allocation": a warm prepared two-hop query returning a few rows allocates
 * at most {@link Connection#EXECUTION_BUDGET_BYTES_PER_OPERATOR} heap bytes per plan operator per
 * execution, counted on the calling thread and the database's worker thread together.
 */
class ExecutionAllocationBudgetTest {

  private static final String TWO_HOP =
      "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) WHERE a.ID = 1000034 RETURN c.ID";
  private static final String TWO_HOP_PARAMETER =
      "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) WHERE a.ID = $id RETURN c.ID";
  private static final int WARMUP = 2_000;
  private static final int EXECUTIONS = 200;
  private static final int ROUNDS = 10;

  @Tag("allocation")
  @Test
  @Timeout(300)
  void aWarmShortQueryAllocatesAConstantPerOperator() {
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20)));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(TWO_HOP);
      assertWarmBudget(database, connection, statement, i -> QueryParameters.empty());
    }
  }

  /**
   * The same warm query with one arena per owner instead of the default execution region stays
   * within the same per-operator allowance.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void aWarmShortQueryWithAnArenaPerOwnerAllocatesAConstantPerOperator() {
    DatabaseOptions options = TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20));
    options = options.withExecution(options.execution().withExecutionRegion(false));
    try (Database database = Database.open(NativeFixtures.benchmarkDatabase(), options);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(TWO_HOP);
      assertWarmBudget(database, connection, statement, i -> QueryParameters.empty());
    }
  }

  /**
   * A warm execution with parameter values, alternating between two values of one type, reuses the
   * plan and stays within the same per-operator allowance; building the execution's parameter
   * values is per-query setup.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void aWarmParameterizedQueryAllocatesAConstantPerOperator() {
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20)));
        Connection connection = database.connect()) {
      QueryParameters first = QueryParameters.empty().withInt64("id", 1000034L);
      QueryParameters second = QueryParameters.empty().withInt64("id", 1000035L);
      PreparedStatement statement = connection.prepare(TWO_HOP_PARAMETER, first);
      assertWarmBudget(database, connection, statement, i -> i % 2 == 0 ? first : second);
      assertEquals(1, statement.plannings(), "every execution reuses the prepared plan");
    }
  }

  private static void assertWarmBudget(
      Database database,
      Connection connection,
      PreparedStatement statement,
      IntFunction<QueryParameters> values) {
    long rows = drain(connection, statement, values.apply(0));
    assertTrue(rows > 0 && rows < 100, "a few rows, got " + rows);
    int operators = operatorCount(statement.plan());
    long budget = Connection.EXECUTION_BUDGET_BYTES_PER_OPERATOR * operators;
    for (int i = 0; i < WARMUP; i++) {
      drain(connection, statement, values.apply(i));
    }
    com.sun.management.ThreadMXBean bean =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long caller = Thread.currentThread().threadId();
    List<Long> perRound = new ArrayList<>();
    long best = Long.MAX_VALUE;
    for (int round = 0; round < ROUNDS && best > budget; round++) {
      long before = bean.getThreadAllocatedBytes(caller);
      long workersBefore = database.scheduler().workerAllocatedBytes();
      for (int i = 0; i < EXECUTIONS; i++) {
        drain(connection, statement, values.apply(i));
      }
      long bytes =
          bean.getThreadAllocatedBytes(caller)
              - before
              + database.scheduler().workerAllocatedBytes()
              - workersBefore;
      long perExecution = bytes / EXECUTIONS;
      perRound.add(perExecution);
      best = Math.min(best, perExecution);
    }
    assertTrue(
        best <= budget,
        "per-execution heap "
            + perRound
            + " bytes over "
            + operators
            + " operators; budget "
            + budget);
  }

  /**
   * The filter across a flattened sibling group saves and restores one selection per re-emitted
   * batch. Over the {@code csr-deletes-db} fixture the query's flatten emits one batch per
   * surviving pair, so the heap allocated per execution divided by the flattened rows is the
   * per-batch cost; it stays within the per-operator batch shell budget, and no native buffer is
   * allocated per batch.
   */
  @Test
  @Timeout(300)
  void aFilterAcrossAFlattenAllocatesNoHeapPerBatch() {
    String query =
        "MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE a <> b RETURN count(*), count(m)";
    try (PipelineFixture fixture =
        PipelineFixture.open(NativeFixtures.path("csr-scan/csr-deletes-db/csr-deletes-db"))) {
      PhysicalPlan plan = fixture.map(query);
      PipelineFixture.Measured measured = fixture.measure(plan, 5);
      // A FLATTEN, or an extend that flattens its bound group in place, counts the
      // rows it exposed one at a time.
      long flattened = 0;
      for (int operator = 0; operator < plan.operatorCount(); operator++) {
        flattened += measured.run().profile().get(QueryProfile.Metric.FLATTENED_ROWS, operator);
      }
      assertTrue(flattened >= 17, "flattened rows " + flattened);
      long perBatch = Math.max(0, measured.workerBytes()) / flattened;
      long budget = operatorCount(plan) * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
      assertTrue(
          perBatch <= budget,
          perBatch + " heap bytes per flattened batch, budget " + budget + "\n" + plan.explain());
      assertEquals(
          measured.ownersAllocated(),
          fixture.measure(plan, 1).ownersAllocated(),
          "no native allocation per batch");
    }
  }

  /**
   * An extend that owns its predicates filters and compacts each window inside the scan: the heap
   * allocated per execution divided by the bound nodes it served stays within the per-operator
   * batch shell budget, and no native buffer is allocated per batch.
   */
  @Test
  @Timeout(300)
  void anExtendWithOwnedPredicatesAllocatesNoHeapPerBatch() {
    // The second conjunct reads the bound node, evaluated per served parent.
    for (String query :
        List.of(
            "MATCH (a:Person)-[s:studyAt]->(o:Organisation) WHERE s.classYear > 2005"
                + " RETURN count(*)",
            "MATCH (a:Person)-[s:studyAt]->(o:Organisation) WHERE s.classYear > 2000 + a.ID % 13"
                + " RETURN count(*)")) {
      assertOwnedPredicatesAllocateNoHeapPerBatch(query);
    }
  }

  /**
   * An undirected relationship whose value is read writes its direction slot per batch of each of
   * its two scans (forward, then backward) into the reused vector: no heap beyond the batch shells
   * and no native allocation per served bound node.
   */
  @Test
  @Timeout(300)
  void anUndirectedRelationshipValueAllocatesNoHeapPerBatch() {
    String query = "MATCH (a:Person)-[k:knows]-(b:Person) WHERE k IS NOT NULL RETURN count(*)";
    try (PipelineFixture fixture = NativeFixtures.benchmarkPipeline()) {
      PhysicalPlan plan = fixture.map(query);
      assertTrue(plan.explain().contains("direction=BOTH"), plan.explain());
      assertBatchesAllocateNoHeap(fixture, plan, "served bound node");
    }
  }

  private static void assertOwnedPredicatesAllocateNoHeapPerBatch(String query) {
    try (PipelineFixture fixture = NativeFixtures.benchmarkPipeline()) {
      PhysicalPlan plan = fixture.map(query);
      assertTrue(plan.explain().contains(" predicates=["), plan.explain());
      assertBatchesAllocateNoHeap(fixture, plan, "served bound node");
    }
  }

  private static void assertBatchesAllocateNoHeap(
      PipelineFixture fixture, PhysicalPlan plan, String unit) {
    PipelineFixture.Measured measured = fixture.measure(plan, 5);
    long served = 0;
    for (int operator = 0; operator < plan.operatorCount(); operator++) {
      served += measured.run().profile().get(QueryProfile.Metric.FLATTENED_ROWS, operator);
    }
    assertTrue(served >= 17, unit + "s " + served);
    long perBatch = Math.max(0, measured.workerBytes()) / served;
    long budget = operatorCount(plan) * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(
        perBatch <= budget,
        perBatch + " heap bytes per " + unit + ", budget " + budget + "\n" + plan.explain());
    assertEquals(
        measured.ownersAllocated(),
        fixture.measure(plan, 1).ownersAllocated(),
        "no native allocation per batch");
  }

  private static long drain(
      Connection connection, PreparedStatement statement, QueryParameters values) {
    long rows = 0;
    try (QueryResult result = connection.execute(statement, values)) {
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        rows += batch.rowCount();
        batch.close();
      }
    }
    return rows;
  }

  /** The distinct physical operators of every pipeline; a sink shared by two counts once. */
  private static int operatorCount(PhysicalPlan plan) {
    Map<PhysicalOperator, Boolean> seen = new IdentityHashMap<>();
    for (Pipeline pipeline : plan.pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        seen.put(operator, Boolean.TRUE);
      }
    }
    return seen.size();
  }
}
