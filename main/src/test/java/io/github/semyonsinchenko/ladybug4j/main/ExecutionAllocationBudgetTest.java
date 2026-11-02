package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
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
  private static final int WARMUP = 2_000;
  private static final int EXECUTIONS = 200;
  private static final int ROUNDS = 10;

  @Test
  @Timeout(300)
  void aWarmShortQueryAllocatesAConstantPerOperator() {
    try (Database database =
            Database.open(
                TestDatabases.benchmark(),
                TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20)));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(TWO_HOP);
      long rows = drain(connection, statement);
      assertTrue(rows > 0 && rows < 100, "a few rows, got " + rows);
      int operators = operatorCount(statement.plan());
      long budget = Connection.EXECUTION_BUDGET_BYTES_PER_OPERATOR * operators;
      for (int i = 0; i < WARMUP; i++) {
        drain(connection, statement);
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
          drain(connection, statement);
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
  }

  private static long drain(Connection connection, PreparedStatement statement) {
    long rows = 0;
    try (QueryResult result = connection.execute(statement)) {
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
