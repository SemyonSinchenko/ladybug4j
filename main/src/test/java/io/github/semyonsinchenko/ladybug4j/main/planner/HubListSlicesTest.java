package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Hub lists split across workers (pipeline runtime spec "Hub lists split across workers"): the 16
 * hubs at offsets 0-15 own most edges and lie in the first node-scan range, which is replicated
 * once per worker, each replica expanding a slice of every list; rows and expansions equal one
 * worker's, also when a second extend follows, and a selective scan keeps its ranges whole.
 */
@Timeout(300)
class HubListSlicesTest {

  private static final int ACCOUNTS = 4_096;
  private static final int HUBS = 16;
  private static final int HUB_DEGREE = 25_000;

  /** The node-scan ranges of the accounts at 2 and 4 workers. */
  private static final int RANGES = 2;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  static final String HUB_SUM =
      "MATCH (h:Account)-[t:Transfer]->(b:Account) WHERE h.hub AND t.u < 900"
          + " RETURN count(*), sum(t.cents)";
  static final String HUB_GROUPS =
      "MATCH (h:Account)-[t:Transfer]->(b:Account) WHERE h.hub AND t.u < 50"
          + " RETURN h.id, b.id % 7, count(*), min(t.cents)";
  static final String HUB_ROWS =
      "MATCH (h:Account)-[t:Transfer]->(b:Account) WHERE h.hub AND t.u < 3"
          + " RETURN h.id, b.id, t.cents";

  /** Both extends estimate enough rows to split lists; only the first may expand slices. */
  static final String HUB_TWO_HOPS =
      "MATCH (h:Account)-[t:Transfer]->(b:Account)-[v:Transfer]->(c:Account)"
          + " WHERE h.hub AND t.u < 20 RETURN count(*), sum(v.cents)";

  /** A filter that keeps half the hubs: rows and expansions stay those of one worker. */
  static final String SOME_HUBS =
      "MATCH (h:Account)-[t:Transfer]->(b:Account) WHERE h.hub AND h.id % 2 = 0 AND t.u < 900"
          + " RETURN count(*), sum(t.cents)";

  static final String ONE_ACCOUNT =
      "MATCH (h:Account)-[t:Transfer]->(b:Account) WHERE h.id < 5 RETURN count(*), sum(t.cents)";

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Account",
                "id",
                property("id", LogicalTypeId.INT64),
                property("hub", LogicalTypeId.BOOL))
            .rel(
                "Transfer",
                "Account",
                "Account",
                property("cents", LogicalTypeId.INT64),
                property("u", LogicalTypeId.INT64));
    Object[] ids = new Object[ACCOUNTS];
    Object[] hubs = new Object[ACCOUNTS];
    for (int a = 0; a < ACCOUNTS; a++) {
      ids[a] = (long) a;
      hubs[a] = a < HUBS;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema).column("Account", "id", ids).column("Account", "hub", hubs);
    long edge = 0;
    for (int a = 0; a < ACCOUNTS; a++) {
      int degree = a < HUBS ? HUB_DEGREE + a * 37 : a % 4;
      for (int k = 0; k < degree; k++) {
        Object cents = edge % 13 == 0 ? null : (edge * 7919) % 100_000;
        tables.edge("Transfer", a, (a * 31L + k * 17L) % ACCOUNTS, cents, (edge * 104_729) % 1_000);
        edge++;
      }
    }
    return InMemoryStorage.of(tables.build());
  }

  private static InMemoryQueries.Outcome run(String query, int threads) {
    return InMemoryQueries.execute(
        STORAGE,
        STATISTICS,
        query,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults(),
        PassSequence.nativeOrder());
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }

  private static long metric(
      InMemoryQueries.Outcome outcome, PhysicalOperatorType type, QueryProfile.Metric metric) {
    long sum = 0;
    for (var pipeline : outcome.plan().pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == type) {
          sum += outcome.profile().get(metric, operator.id());
        }
      }
    }
    return sum;
  }

  /** The morsels of the node scans of pipelines that extend from them. */
  private static long extendedScanMorsels(InMemoryQueries.Outcome outcome) {
    long sum = 0;
    for (var pipeline : outcome.plan().pipelines()) {
      boolean extending = false;
      for (PhysicalOperator operator : pipeline.operators()) {
        extending |= operator.type() == PhysicalOperatorType.SCAN_REL_TABLE;
      }
      PhysicalOperator source = pipeline.operators().getFirst();
      if (extending && source.type() == PhysicalOperatorType.SCAN_NODE_TABLE) {
        sum += outcome.profile().get(QueryProfile.Metric.MORSELS, source.id());
      }
    }
    return sum;
  }

  @Test
  void aHubRangeIsReplicatedPerWorkerAndEveryEdgeExpandsOnce() {
    for (String query : List.of(HUB_SUM, HUB_GROUPS, HUB_ROWS, HUB_TWO_HOPS)) {
      InMemoryQueries.Outcome serial = run(query, 1);
      long expansions =
          metric(serial, PhysicalOperatorType.SCAN_REL_TABLE, QueryProfile.Metric.EXPANSIONS);
      assertTrue(expansions > 0, query);
      for (int threads : new int[] {2, 4}) {
        InMemoryQueries.Outcome parallel = run(query, threads);
        assertEquals(sorted(serial.rows()), sorted(parallel.rows()), query + " " + threads);
        // The hubs' lists of about 25,000 rows are cut into one slice per 8,192 rows begun, at
        // most one per worker: threads - 1 replicas. When the scan decodes only `hub`, it owns
        // `h.hub`, which has no statistics estimate, so its two ranges of 2,048 nodes are then
        // sliced as a scan without predicates is: about four pieces per worker in all. When it
        // also decodes `id`, the predicate stays sampled and the two ranges stay whole.
        boolean sampled = parallel.plan().explain().contains("scanPredicates=[");
        long own = sampled ? RANGES : 4L * threads;
        assertEquals(threads - 1 + own, extendedScanMorsels(parallel), query + " " + threads);
        assertEquals(
            expansions,
            metric(parallel, PhysicalOperatorType.SCAN_REL_TABLE, QueryProfile.Metric.EXPANSIONS),
            query + " " + threads);
      }
    }
  }

  @Test
  void aFilterKeepingSomeHubsExpandsEveryKeptEdgeOnce() {
    InMemoryQueries.Outcome serial = run(SOME_HUBS, 1);
    long expansions =
        metric(serial, PhysicalOperatorType.SCAN_REL_TABLE, QueryProfile.Metric.EXPANSIONS);
    for (int threads : new int[] {2, 4}) {
      InMemoryQueries.Outcome parallel = run(SOME_HUBS, threads);
      assertEquals(sorted(serial.rows()), sorted(parallel.rows()), "" + threads);
      assertEquals(
          expansions,
          metric(parallel, PhysicalOperatorType.SCAN_REL_TABLE, QueryProfile.Metric.EXPANSIONS),
          "" + threads);
    }
  }

  @Test
  void aSelectiveScanKeepsItsRangesWhole() {
    InMemoryQueries.Outcome serial = run(ONE_ACCOUNT, 1);
    InMemoryQueries.Outcome parallel = run(ONE_ACCOUNT, 4);
    assertEquals(serial.rows(), parallel.rows());
    assertEquals(RANGES, extendedScanMorsels(parallel));
  }
}
