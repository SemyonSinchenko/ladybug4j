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
 * Skewed fan-out of a small node scan (pipeline runtime spec "Small expanding sources split their
 * morsels" and "Hub lists split across workers"): a scan of 1,200 places, four of which own lists
 * of about 70,000 items, is one range; its long lists are replicated per worker and the range's own
 * morsel is then sliced, where before the slices alone kept every hub list on one worker. A scan of
 * 10,240 places of four items each, five ranges, slices to about four pieces per worker. Rows and
 * expansions equal one worker's.
 */
@Timeout(300)
class SkewedFanOutMorselsTest {

  private static final int PLACES = 1_200;
  private static final int HUBS = 4;
  private static final int HUB_DEGREE = 70_000;
  private static final int ITEMS = 4_096;
  private static final int MANY_PLACES = 10_240;

  private static final InMemoryStorage HUB_STORAGE = storage(PLACES, true);
  private static final PlannerStatistics HUB_STATISTICS = InMemoryStatistics.of(HUB_STORAGE);
  private static final InMemoryStorage FLAT_STORAGE = storage(MANY_PLACES, false);
  private static final PlannerStatistics FLAT_STATISTICS = InMemoryStatistics.of(FLAT_STORAGE);

  static final String BY_PLACE =
      "MATCH (p:Place)-[e:Holds]->(i:Item) RETURN p.id % 5, count(*), sum(e.w)";
  static final String ROWS = "MATCH (p:Place)-[e:Holds]->(i:Item) WHERE e.w < 3 RETURN p.id, i.id";
  static final String WITH_PREDICATE =
      "MATCH (p:Place)-[e:Holds]->(i:Item) WHERE p.id >= 0 RETURN count(*), sum(e.w)";

  private static InMemoryStorage storage(int places, boolean hubs) {
    TestCatalog schema =
        new TestCatalog()
            .node("Place", "id", property("id", LogicalTypeId.INT64))
            .node("Item", "id", property("id", LogicalTypeId.INT64))
            .rel("Holds", "Place", "Item", property("w", LogicalTypeId.INT64));
    Object[] placeIds = new Object[places];
    for (int p = 0; p < places; p++) {
      placeIds[p] = (long) p;
    }
    Object[] itemIds = new Object[ITEMS];
    for (int i = 0; i < ITEMS; i++) {
      itemIds[i] = (long) i;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Place", "id", placeIds)
            .column("Item", "id", itemIds);
    long edge = 0;
    for (int p = 0; p < places; p++) {
      int degree = hubs && p >= 100 && p < 100 + HUBS ? HUB_DEGREE + p * 13 : 4;
      for (int k = 0; k < degree; k++) {
        Object w = edge % 11 == 0 ? null : (edge * 7919) % 1_000;
        tables.edge("Holds", p, (p * 31L + k * 17L) % ITEMS, w);
        edge++;
      }
    }
    return InMemoryStorage.of(tables.build());
  }

  private static InMemoryQueries.Outcome run(
      InMemoryStorage storage, PlannerStatistics statistics, String query, int threads) {
    return InMemoryQueries.execute(
        storage,
        statistics,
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

  private static long expansions(InMemoryQueries.Outcome outcome) {
    long sum = 0;
    for (var pipeline : outcome.plan().pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == PhysicalOperatorType.SCAN_REL_TABLE) {
          sum += outcome.profile().get(QueryProfile.Metric.EXPANSIONS, operator.id());
        }
      }
    }
    return sum;
  }

  /** The morsels of the node scan feeding the extend. */
  private static long scanMorsels(InMemoryQueries.Outcome outcome) {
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
  void hubListsOfAOneRangeScanAreReplicatedAndItsRangeSliced() {
    for (String query : List.of(BY_PLACE, ROWS)) {
      InMemoryQueries.Outcome serial = run(HUB_STORAGE, HUB_STATISTICS, query, 1);
      long expansions = expansions(serial);
      assertTrue(expansions > 0, query);
      assertEquals(1, scanMorsels(serial), query);
      // The hub lists of about 70,000 rows are cut into one slice per 8,192 rows begun, at most one
      // per worker (2, 4, 8 slices: 1, 3, 7 replicas), and the 1,200-row range into
      // min(4 * workers, 1,200 / 64) = 8, 16, 18 slices of at least 64 rows.
      int[][] cases = {{2, 1 + 8}, {4, 3 + 16}, {8, 7 + 18}};
      for (int[] threadsAndMorsels : cases) {
        int threads = threadsAndMorsels[0];
        InMemoryQueries.Outcome parallel = run(HUB_STORAGE, HUB_STATISTICS, query, threads);
        assertEquals(sorted(serial.rows()), sorted(parallel.rows()), query + " " + threads);
        assertEquals(expansions, expansions(parallel), query + " " + threads);
        if (query.equals(BY_PLACE)) {
          // The filtered extend of ROWS estimates too few rows to split lists.
          assertEquals(threadsAndMorsels[1], scanMorsels(parallel), query + " " + threads);
        }
      }
    }
  }

  @Test
  void aScanWithAnUnselectivePredicateIsSlicedAfterItsHubsAreReplicated() {
    // `p.id >= 0` keeps every place by the statistics, so the range is sliced as without it:
    // 3 replicas and 16 slices at 4 workers. The slices rank the rows before the predicate.
    InMemoryQueries.Outcome serial = run(HUB_STORAGE, HUB_STATISTICS, WITH_PREDICATE, 1);
    InMemoryQueries.Outcome parallel = run(HUB_STORAGE, HUB_STATISTICS, WITH_PREDICATE, 4);
    assertEquals(serial.rows(), parallel.rows());
    assertEquals(expansions(serial), expansions(parallel));
    assertEquals(3 + 16, scanMorsels(parallel));
  }

  @Test
  void fewRangesPerWorkerAreSlicedToAboutFourPerWorker() {
    InMemoryQueries.Outcome serial = run(FLAT_STORAGE, FLAT_STATISTICS, BY_PLACE, 1);
    long expansions = expansions(serial);
    assertEquals(4L * MANY_PLACES, expansions);
    // Five aligned ranges of 2,048 places at 2 and 4 workers: sliced into ceil(8 / 5) = 2 and
    // ceil(16 / 5) = 4 pieces each.
    int[][] cases = {{2, 10}, {4, 20}};
    for (int[] threadsAndMorsels : cases) {
      int threads = threadsAndMorsels[0];
      InMemoryQueries.Outcome parallel = run(FLAT_STORAGE, FLAT_STATISTICS, BY_PLACE, threads);
      assertEquals(sorted(serial.rows()), sorted(parallel.rows()), "" + threads);
      assertEquals(expansions, expansions(parallel), "" + threads);
      assertEquals(threadsAndMorsels[1], scanMorsels(parallel), "" + threads);
    }
  }
}
