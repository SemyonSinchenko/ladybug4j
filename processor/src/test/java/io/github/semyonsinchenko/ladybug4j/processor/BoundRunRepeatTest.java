package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanRelTable;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Bound runs with repeated bound nodes: {@code (x)-[:S]->(b)-[:R]->(d), (x)-[:T]->(c)} as a node
 * scan, an extend flattening {@code x}, an extend flattening {@code b}, and an extend of {@code x}
 * that serves runs captured from the first extend. The last extend is asked for each {@code x} once
 * per {@code (b, d)} batch, and hubs make its lists span batches, so a repeated parent whose range
 * left the current batch is captured again on its own. Rows against a Java reference.
 */
class BoundRunRepeatTest {

  private static final int NODES = 60;

  private record Graph(
      InMemoryTables tables, List<List<Integer>> s, List<List<Integer>> r, List<List<Integer>> t) {}

  private static Graph graph() {
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel("S", "N", "N")
            .rel("R", "N", "N")
            .rel("T", "N", "N");
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    List<List<Integer>> s = lists();
    List<List<Integer>> r = lists();
    List<List<Integer>> t = lists();
    Random random = new Random(1062);
    for (int x = 0; x < NODES; x++) {
      int sDegree = x % 4 == 0 ? 0 : 1 + random.nextInt(3);
      int rDegree = x % 5 == 0 ? 0 : 1 + random.nextInt(3);
      int tDegree = x % 6 == 0 ? 0 : 1 + random.nextInt(4);
      boolean hub = x == 7 || x == 30 || x == 31;
      if (x == 7 || x == 30) {
        tDegree = 4_100;
      }
      if (x == 31) {
        tDegree = 2_047;
      }
      if (x == 2 || x == 3) {
        rDegree = 2;
      }
      if (hub) {
        sDegree = 3;
      }
      for (int i = 0; i < sDegree; i++) {
        // A hub's neighbours (2 and 3) have R edges, so the last extend is asked for the hub again.
        int b = hub ? 2 + i % 2 : random.nextInt(NODES);
        builder.edge("S", x, b);
        s.get(x).add(b);
      }
      for (int i = 0; i < rDegree; i++) {
        int d = random.nextInt(NODES);
        builder.edge("R", x, d);
        r.get(x).add(d);
      }
      for (int i = 0; i < tDegree; i++) {
        int c = random.nextInt(NODES);
        builder.edge("T", x, c);
        t.get(x).add(c);
      }
    }
    return new Graph(builder.build(), s, r, t);
  }

  private static List<List<Integer>> lists() {
    List<List<Integer>> lists = new ArrayList<>();
    for (int i = 0; i < NODES; i++) {
      lists.add(new ArrayList<>());
    }
    return lists;
  }

  /** Order-independent digest of one (x, b, d, c) row. */
  private static long digest(long x, long b, long d, long c) {
    long h = x * 0x9E3779B97F4A7C15L;
    h = (h ^ b) * 0xC2B2AE3D27D4EB4FL;
    h = (h ^ d) * 0x165667B19E3779F9L;
    return (h ^ c) * 0x27D4EB2F165667C5L;
  }

  @Test
  @Timeout(120)
  void repeatedParentsMatchTheReferenceAtOneAndThreeWorkers() {
    Graph graph = graph();
    try (InMemoryTables tables = graph.tables()) {
      long rows = 0;
      long expected = 0;
      for (int x = 0; x < NODES; x++) {
        for (int b : graph.s().get(x)) {
          for (int d : graph.r().get(b)) {
            for (int c : graph.t().get(x)) {
              rows++;
              expected += digest(x, b, d, c);
            }
          }
        }
      }
      for (int threads : new int[] {1, 3}) {
        long[] outcome = run(tables, threads);
        assertEquals(rows, outcome[0], threads + " workers: rows");
        assertEquals(expected, outcome[1], threads + " workers: row digest");
        assertTrue(outcome[2] > 0, "the last extend serves bound runs");
      }
    }
  }

  /** Rows, their digest sum and the last extend's bound runs. */
  private static long[] run(InMemoryTables tables, int threads) {
    NodeTableSource nodes = tables.nodeTable("N");
    ScanNodeTable scan =
        new ScanNodeTable(
            0,
            "x",
            List.of(
                new ScanNodeTable.TableScan(
                    nodes, List.of(NodeTableSource.INTERNAL_ID_COLUMN_ID), Map.of())),
            0);
    ScanRelTable flattenX =
        new ScanRelTable(
            1,
            scan,
            "s",
            "FWD",
            List.of(
                new ScanRelTable.RelScan(
                    tables.relTable("S"), RelDirection.FWD, nodes.tableId(), List.of(0))),
            new DataPos(0, 0),
            1,
            new int[] {0, 1},
            List.of(),
            true,
            Set.of(0));
    ScanRelTable flattenB =
        new ScanRelTable(
            2,
            flattenX,
            "r",
            "FWD",
            List.of(
                new ScanRelTable.RelScan(
                    tables.relTable("R"), RelDirection.FWD, nodes.tableId(), List.of(0))),
            new DataPos(1, 0),
            2,
            new int[] {0, 1, 2},
            List.of(),
            true,
            Set.of(0, 1));
    ScanRelTable runs =
        new ScanRelTable(
            3,
            flattenB,
            "t",
            "FWD",
            List.of(
                new ScanRelTable.RelScan(
                    tables.relTable("T"), RelDirection.FWD, nodes.tableId(), List.of(0))),
            new DataPos(0, 0),
            3,
            new int[] {0, 1, 2, 3});
    ResultSetDescriptor descriptor =
        new ResultSetDescriptor(
            List.of(
                chunk(true, "x._ID"),
                chunk(true, "b._ID"),
                chunk(false, "d._ID"),
                chunk(false, "c._ID")));
    ResultCollector collector =
        new ResultCollector(
            4,
            runs,
            true,
            List.of("x", "b", "d", "c"),
            List.of(
                LogicalTypeId.INTERNAL_ID,
                LogicalTypeId.INTERNAL_ID,
                LogicalTypeId.INTERNAL_ID,
                LogicalTypeId.INTERNAL_ID),
            List.of(new DataPos(0, 0), new DataPos(1, 0), new DataPos(2, 0), new DataPos(3, 0)),
            new int[] {0, 1, 2, 3},
            descriptor);
    PhysicalPlan physical = TestPlans.plan(descriptor, scan, flattenX, flattenB, runs, collector);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("bound-run-repeat", ScopeRole.QUERY)) {
      ExecutionContext context =
          TestPlans.context(governor, scope, ExecutionOptions.withThreads(threads));
      long rows;
      long digest = 0;
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          ResultBatches.Drained drained = ResultBatches.execute(scheduler, physical, context)) {
        rows = drained.rowCount();
        for (long row = 0; row < rows; row++) {
          digest +=
              digest(
                  drained.getInternalId(row, 0).offset(),
                  drained.getInternalId(row, 1).offset(),
                  drained.getInternalId(row, 2).offset(),
                  drained.getInternalId(row, 3).offset());
        }
      }
      return new long[] {
        rows, digest, context.profile().get(QueryProfile.Metric.BOUND_RUNS, runs.id())
      };
    }
  }

  private static ResultSetDescriptor.ChunkDescriptor chunk(boolean flat, String name) {
    return new ResultSetDescriptor.ChunkDescriptor(
        false, flat, List.of(name), List.of(LogicalTypeId.INTERNAL_ID), false);
  }
}
