package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG;
import static io.github.semyonsinchenko.ladybug4j.processor.IterativePipelineTest.policy;
import static io.github.semyonsinchenko.ladybug4j.processor.IterativePipelineTest.topology;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.context;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.CountChainRuntime;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.LevelRunner;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.lang.foreign.MemorySegment;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The CSR copies of the count chains: list lengths, a prefix sum and the lists, built in levels of
 * jobs over morsels of from-table offsets. A copy holds every row of every list exactly once at one
 * and three slots, over a graph of several morsels with empty and skewed lists; the copy of the
 * opposite stored direction groups the same rows as a transpose; a cancellation between the levels
 * fails the copy and leaves no bytes reserved.
 */
@Timeout(60)
class CountChainCopyTest {

  private static final int NODES = 5000;

  /** Node 0 is a hub with every other node as a neighbour; a third of the nodes have no rows. */
  private static InMemoryTables tables(TestCatalog.StoredDirections stored) {
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) ids[i] = (long) i;
    InMemoryTables.Builder builder =
        InMemoryTables.builder(
                new TestCatalog()
                    .node("N", "id", TestCatalog.property("id", LogicalTypeId.INT64))
                    .rel(
                        "E",
                        "N",
                        "N",
                        stored,
                        TestCatalog.Multiplicity.MANY,
                        TestCatalog.Multiplicity.MANY,
                        TestCatalog.property("weight", LogicalTypeId.INT64)))
            .column("N", "id", ids);
    // Every row carries the weight property that the borrowed recursive plan reads.
    for (int w = 1; w < NODES; w++) builder.edge("E", 0, w, 1L);
    Random random = new Random(110);
    for (int e = 0; e < 3 * NODES; e++) {
      int v = random.nextInt(NODES);
      if (v % 3 != 1) builder.edge("E", v, random.nextInt(NODES), 1L);
    }
    return builder.build();
  }

  private static void withRuntime(
      InMemoryTables tables, int threads, Consumer<LevelRunner> beforeRun, RuntimeTest test) {
    try (var scheduler = TaskScheduler.create(threads);
        var scope = MemoryScope.create("copy", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(1L << 28, new MemoryMetrics());
      var plan =
          IterativePipelineTest.plan(
              new RecursiveTestOperator(
                  topology(tables, 1),
                  policy(1, 0),
                  new long[] {0},
                  Long.MAX_VALUE,
                  null,
                  null,
                  null));
      var context =
          context(
              governor,
              scope,
              new ExecutionOptions(threads, Duration.ofSeconds(30), Duration.ofSeconds(30)));
      context.start(plan, null);
      try (var runner = new LevelRunner(plan, plan.pipelines().getFirst(), context, scheduler)) {
        beforeRun.accept(runner);
        test.run(new CountChainRuntime(runner), context);
      }
      assertEquals(0, governor.outstandingBytes(), "bytes left reserved");
    }
  }

  private interface RuntimeTest {
    void run(CountChainRuntime runtime, ExecutionContext context);
  }

  private static CountChainRuntime.Hop hop(InMemoryTables tables, RelDirection direction) {
    RelTableSource table = tables.relTable("E");
    NodeTableSource nodes = tables.nodeTable("N");
    return new CountChainRuntime.Hop(table, direction, nodes, nodes);
  }

  /** Each list of a copy, sorted, so that copies in different row orders compare equal. */
  private static long[][] lists(CountChainRuntime.Adjacency copy) {
    MemorySegment starts = copy.starts();
    MemorySegment targets = copy.targets();
    long[][] lists = new long[NODES][];
    for (int v = 0; v < NODES; v++) {
      long begin = starts.getAtIndex(LE_LONG, v);
      long end = starts.getAtIndex(LE_LONG, v + 1);
      long[] list = new long[(int) (end - begin)];
      for (int i = 0; i < list.length; i++) list[i] = targets.getAtIndex(LE_LONG, begin + i);
      Arrays.sort(list);
      lists[v] = list;
    }
    return lists;
  }

  private static long[][] reference(boolean forward) {
    List<List<Long>> rows = new ArrayList<>();
    for (int v = 0; v < NODES; v++) rows.add(new ArrayList<>());
    // The builder's rows, replayed: the hub, then the seeded random rows.
    for (int w = 1; w < NODES; w++) rows.get(forward ? 0 : w).add(forward ? (long) w : 0L);
    Random random = new Random(110);
    for (int e = 0; e < 3 * NODES; e++) {
      int v = random.nextInt(NODES);
      if (v % 3 != 1) {
        int w = random.nextInt(NODES);
        rows.get(forward ? v : w).add((long) (forward ? w : v));
      }
    }
    long[][] lists = new long[NODES][];
    for (int v = 0; v < NODES; v++) {
      lists[v] = rows.get(v).stream().mapToLong(Long::longValue).sorted().toArray();
    }
    return lists;
  }

  @Test
  void aCopyHoldsEveryRowOnceAtOneAndThreeSlots() {
    for (int threads : new int[] {1, 3}) {
      try (InMemoryTables tables = tables(TestCatalog.StoredDirections.BOTH)) {
        withRuntime(
            tables,
            threads,
            runner -> {},
            (runtime, context) -> {
              try (var forward = runtime.adjacency(hop(tables, RelDirection.FWD));
                  var backward = runtime.adjacency(hop(tables, RelDirection.BWD))) {
                assertArrayEquals(reference(true), lists(forward), "forward " + threads);
                assertArrayEquals(reference(false), lists(backward), "backward " + threads);
              }
            });
      }
    }
  }

  @Test
  void theOppositeDirectionGroupsTheRowsAsATransposeDoes() {
    long[][] transposed;
    try (InMemoryTables tables = tables(TestCatalog.StoredDirections.FWD)) {
      long[][][] out = new long[1][][];
      withRuntime(
          tables,
          3,
          runner -> {},
          (runtime, context) -> {
            try (var copy = runtime.transposed(hop(tables, RelDirection.FWD))) {
              out[0] = lists(copy);
            }
          });
      transposed = out[0];
    }
    try (InMemoryTables tables = tables(TestCatalog.StoredDirections.BOTH)) {
      withRuntime(
          tables,
          3,
          runner -> {},
          (runtime, context) -> {
            try (var copy = runtime.transposed(hop(tables, RelDirection.FWD))) {
              assertArrayEquals(transposed, lists(copy));
            }
          });
    }
    assertArrayEquals(reference(false), transposed);
  }

  @Test
  void aCancellationBetweenTheLevelsFailsTheCopyAndReleasesItsBytes() {
    try (InMemoryTables tables = tables(TestCatalog.StoredDirections.BOTH)) {
      AtomicInteger jobs = new AtomicInteger();
      ExecutionContext[] started = new ExecutionContext[1];
      withRuntime(
          tables,
          3,
          runner ->
              runner.afterJobDone(
                  () -> {
                    // The first job of the length level ends: cancel before the fill level.
                    if (jobs.incrementAndGet() == 1) started[0].cancel();
                  }),
          (runtime, context) -> {
            started[0] = context;
            QueryExecutionException failure =
                assertThrows(
                    QueryExecutionException.class,
                    () -> runtime.adjacency(hop(tables, RelDirection.FWD)).close());
            assertTrue(failure.getMessage().toLowerCase().contains("cancel"), failure.getMessage());
          });
      assertTrue(jobs.get() >= 1);
    }
  }
}
