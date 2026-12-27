package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.call;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.literal;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanPredicates;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanRelTable;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyKey;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyWindow;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * An extend planned with a temporal adjacency reads through it when the store attaches one and
 * reads every edge otherwise (off, memory denied, being built, unsupported type, closed store),
 * with the plain extend's rows in every case; the profile reports the access path per operator as
 * {@code REBUILT} or {@code SCAN(<reason>)}, the edges skipped, and the build time.
 */
class TemporalAdjacencyExtendTest {

  private static final int NODES = 30;
  private static final long LOW = 300;
  private static final long HIGH = 320;
  private static final List<String> NAMES = List.of("a._ID", "b._ID", "r._ID", "r.ts");

  /** {@code N} nodes and a forward {@code E(ts INT64, note STRING)} with ties and nulls. */
  private static InMemoryTables tables() {
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("ts", LogicalTypeId.INT64),
                property("note", LogicalTypeId.STRING));
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    int edge = 0;
    for (int src = 0; src < NODES; src++) {
      int degree = src == 4 ? 3_000 : (src * 7) % 13;
      for (int k = 0; k < degree; k++) {
        Long ts = edge % 29 == 3 ? null : (long) ((edge * 7919) % 1000);
        builder.edge("E", src, (src + k) % NODES, ts, "n" + edge);
        edge++;
      }
    }
    return builder.build();
  }

  /** One execution's rows, in order, and its profile line text. */
  private record Run(List<String> rows, QueryProfile profile, String rendered) {}

  /**
   * Runs {@code MATCH (a:N)-[r:E]->(b) WHERE r.ts >= LOW AND r.ts < HIGH RETURN a, b, r, r.ts} as a
   * scan, an extend owning both conjuncts, and a collector; {@code key} plans the temporal
   * adjacency (or {@code null}).
   */
  private static Run run(
      InMemoryTables tables, TemporalAdjacencyStore store, TemporalAdjacencyKey key, int threads) {
    NodeTableSource nodes = tables.nodeTable("N");
    RelTableSource rels = tables.relTable("E");
    ScanNodeTable scan =
        new ScanNodeTable(
            0,
            "a",
            List.of(
                new ScanNodeTable.TableScan(
                    nodes, List.of(NodeTableSource.INTERNAL_ID_COLUMN_ID), Map.of())),
            0);
    ScanRelTable.AdjacencyPlan plan =
        key == null
            ? null
            : new ScanRelTable.AdjacencyPlan(
                key, TemporalAdjacencyBounds.of(true, LOW, true, true, HIGH, false));
    List<ScanPredicates.Candidate> owned =
        List.of(
            new ScanPredicates.Candidate(
                call(
                    "GREATER_THAN_EQUALS",
                    ref(LogicalTypeId.INT64, 1, 2),
                    literal(LogicalTypeId.INT64, LOW)),
                List.of(2)),
            new ScanPredicates.Candidate(
                call(
                    "LESS_THAN",
                    ref(LogicalTypeId.INT64, 1, 2),
                    literal(LogicalTypeId.INT64, HIGH)),
                List.of(2)));
    ScanRelTable extend =
        new ScanRelTable(
            1,
            scan,
            "r",
            "FWD",
            List.of(
                new ScanRelTable.RelScan(
                    rels, RelDirection.FWD, nodes.tableId(), List.of(0, 1, 2), plan)),
            new DataPos(0, 0),
            1,
            new int[] {0, 1},
            owned,
            true,
            Set.of(0),
            store);
    ResultSetDescriptor descriptor =
        new ResultSetDescriptor(
            List.of(
                // The extend flattens the bound group in place, as the mapper fuses a Flatten.
                new ResultSetDescriptor.ChunkDescriptor(
                    false, true, List.of("a._ID"), List.of(LogicalTypeId.INTERNAL_ID), false),
                new ResultSetDescriptor.ChunkDescriptor(
                    false,
                    false,
                    List.of("b._ID", "r._ID", "r.ts"),
                    List.of(
                        LogicalTypeId.INTERNAL_ID, LogicalTypeId.INTERNAL_ID, LogicalTypeId.INT64),
                    false)));
    ResultCollector collector =
        new ResultCollector(
            2,
            extend,
            true,
            NAMES,
            List.of(
                LogicalTypeId.INTERNAL_ID,
                LogicalTypeId.INTERNAL_ID,
                LogicalTypeId.INTERNAL_ID,
                LogicalTypeId.INT64),
            List.of(new DataPos(0, 0), new DataPos(1, 0), new DataPos(1, 1), new DataPos(1, 2)),
            new int[] {0, 1},
            descriptor);
    PhysicalPlan physical = TestPlans.plan(descriptor, scan, extend, collector);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("temporal-extend", ScopeRole.QUERY)) {
      ExecutionContext context =
          TestPlans.context(governor, scope, ExecutionOptions.withThreads(threads));
      List<String> rows = new ArrayList<>();
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          ResultBatches.Drained drained = ResultBatches.execute(scheduler, physical, context)) {
        for (long row = 0; row < drained.rowCount(); row++) {
          rows.add(
              drained.getInternalId(row, 0)
                  + " "
                  + drained.getInternalId(row, 1)
                  + " "
                  + drained.getInternalId(row, 2)
                  + " "
                  + drained.getLong(row, 3));
        }
      }
      QueryProfile profile = context.profile();
      return new Run(rows, profile, profile.render(physical));
    }
  }

  private static TemporalAdjacencyKey key(InMemoryTables tables, int column) {
    return new TemporalAdjacencyKey(tables.relTable("E").relTableId(), RelDirection.FWD, column);
  }

  @Test
  @Timeout(60)
  void aRebuiltExtendReturnsThePlainRowsAndDisclosesTheAccessPath() {
    try (InMemoryTables tables = tables();
        MemoryScope storeScope = MemoryScope.create("temporal-store", ScopeRole.QUERY)) {
      MemoryGovernor derived = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TemporalAdjacencyStore store = new TemporalAdjacencyStore(derived, storeScope, true)) {
        Run plain = run(tables, null, null, 1);
        assertTrue(plain.rows().size() > 10, "rows " + plain.rows().size());
        assertNull(plain.profile().adjacencyMode(1));

        Run first = run(tables, store, key(tables, 2), 1);
        assertEquals(plain.rows(), first.rows());
        assertEquals("REBUILT", first.profile().adjacencyMode(1));
        assertTrue(first.profile().get(QueryProfile.Metric.ADJACENCY_BUILD_NANOS, 1) > 0);
        long skipped = first.profile().get(QueryProfile.Metric.ADJACENCY_EDGES_SKIPPED, 1);
        assertTrue(skipped > 0);
        assertEquals(
            plain.profile().get(QueryProfile.Metric.PREDICATE_ROWS_DROPPED, 1),
            skipped + first.profile().get(QueryProfile.Metric.PREDICATE_ROWS_DROPPED, 1));
        assertTrue(first.rendered().contains(" adjacency=REBUILT"), first.rendered());
        assertTrue(first.rendered().contains(" adjacency_edges_skipped=" + skipped));

        // Steady state: the structure is resident, nothing is built.
        Run second = run(tables, store, key(tables, 2), 1);
        assertEquals(plain.rows(), second.rows());
        assertEquals("REBUILT", second.profile().adjacencyMode(1));
        assertEquals(0, second.profile().get(QueryProfile.Metric.ADJACENCY_BUILD_NANOS, 1));

        // Four workers: the same rows as a multiset.
        List<String> expected = new ArrayList<>(plain.rows());
        List<String> parallel = new ArrayList<>(run(tables, store, key(tables, 2), 4).rows());
        Collections.sort(expected);
        Collections.sort(parallel);
        assertEquals(expected, parallel);
      }
      assertEquals(0, derived.outstandingBytes());
    }
  }

  @Test
  @Timeout(60)
  void everyFallbackReadsEveryEdgeWithItsReason() throws Exception {
    try (InMemoryTables tables = tables();
        MemoryScope storeScope = MemoryScope.create("temporal-fallback", ScopeRole.QUERY)) {
      List<String> plain = run(tables, null, null, 1).rows();

      MemoryGovernor derived = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TemporalAdjacencyStore off = new TemporalAdjacencyStore(derived, storeScope, false)) {
        Run run = run(tables, off, key(tables, 2), 1);
        assertEquals(plain, run.rows());
        assertEquals("SCAN(off)", run.profile().adjacencyMode(1));
        assertTrue(run.rendered().contains(" adjacency=SCAN(off)"), run.rendered());
        assertEquals(0, run.profile().get(QueryProfile.Metric.ADJACENCY_EDGES_SKIPPED, 1));
      }

      MemoryGovernor tiny = new MemoryGovernor(4096, new MemoryMetrics());
      try (TemporalAdjacencyStore denied = new TemporalAdjacencyStore(tiny, storeScope, true)) {
        Run run = run(tables, denied, key(tables, 2), 1);
        assertEquals(plain, run.rows());
        assertTrue(
            run.profile().adjacencyMode(1).startsWith("SCAN(memory denied: "),
            run.profile().adjacencyMode(1));
      }
      assertEquals(0, tiny.outstandingBytes());

      try (TemporalAdjacencyStore unsupported =
          new TemporalAdjacencyStore(derived, storeScope, true)) {
        // The owned window reads column 2; the plan names the STRING column 3.
        Run run = run(tables, unsupported, key(tables, 3), 1);
        assertEquals(plain, run.rows());
        assertTrue(
            run.profile().adjacencyMode(1).startsWith("SCAN(unsupported property type STRING"),
            run.profile().adjacencyMode(1));
      }

      TemporalAdjacencyStore closed = new TemporalAdjacencyStore(derived, storeScope, true);
      closed.close();
      Run afterClose = run(tables, closed, key(tables, 2), 1);
      assertEquals(plain, afterClose.rows());
      assertEquals(TemporalAdjacencyStore.SCAN_CLOSED, afterClose.profile().adjacencyMode(1));

      try (TemporalAdjacencyStore building =
          new TemporalAdjacencyStore(derived, storeScope, true)) {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
          Future<String> builder =
              other.submit(
                  () -> {
                    try (TemporalAdjacencyWindow window =
                        new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL)) {
                      building.attach(
                          key(tables, 2),
                          tables.relTable("E"),
                          TestPlans.unreadFile().acquireReadSnapshot(),
                          () -> {
                            started.countDown();
                            try {
                              if (!release.await(30, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("not released");
                              }
                            } catch (InterruptedException interrupted) {
                              Thread.currentThread().interrupt();
                              throw new IllegalStateException(interrupted);
                            }
                          },
                          window);
                      return window.accessPath();
                    }
                  });
          assertTrue(started.await(30, TimeUnit.SECONDS));
          Run run;
          try {
            run = run(tables, building, key(tables, 2), 1);
          } finally {
            release.countDown();
          }
          assertEquals(plain, run.rows());
          assertEquals("SCAN(being built)", run.profile().adjacencyMode(1));
          assertEquals("REBUILT", builder.get(30, TimeUnit.SECONDS));
        } finally {
          other.shutdownNow();
          assertTrue(other.awaitTermination(30, TimeUnit.SECONDS));
        }
      }
      assertEquals(0, derived.outstandingBytes());
    }
  }

  @Test
  void aPlannedAdjacencyNeedsAStoreAndItsOwnTable() {
    try (InMemoryTables tables = tables()) {
      RelTableSource rels = tables.relTable("E");
      ScanRelTable.AdjacencyPlan backward =
          new ScanRelTable.AdjacencyPlan(
              new TemporalAdjacencyKey(rels.relTableId(), RelDirection.BWD, 2),
              TemporalAdjacencyBounds.ALL);
      assertThrows(
          IllegalArgumentException.class,
          () -> new ScanRelTable.RelScan(rels, RelDirection.FWD, 0, List.of(0, 2), backward));
      ScanRelTable.RelScan planned =
          new ScanRelTable.RelScan(
              rels,
              RelDirection.FWD,
              0,
              List.of(0, 2),
              new ScanRelTable.AdjacencyPlan(key(tables, 2), TemporalAdjacencyBounds.ALL));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              new ScanRelTable(
                  1,
                  null,
                  "r",
                  "FWD",
                  List.of(planned),
                  new DataPos(0, 0),
                  1,
                  new int[] {0, 1},
                  List.of(),
                  false,
                  Set.of(),
                  null));
    }
  }

  @Test
  void accessPathsOfSeveralMorselsAreListedOnce() {
    assertEquals("REBUILT", OperatorProfile.combineAdjacencyModes(null, "REBUILT"));
    assertEquals("REBUILT", OperatorProfile.combineAdjacencyModes("REBUILT", "REBUILT"));
    assertEquals(
        "SCAN(being built)|REBUILT",
        OperatorProfile.combineAdjacencyModes("SCAN(being built)", "REBUILT"));
    assertEquals(
        "SCAN(x)|REBUILT", OperatorProfile.combineAdjacencyModes("SCAN(x)|REBUILT", "REBUILT"));
    assertEquals(
        "SCAN(x)|REBUILT|SCAN(y, z)",
        OperatorProfile.combineAdjacencyModes("SCAN(x)|REBUILT", "REBUILT|SCAN(y, z)"));
    assertEquals("SCAN(x)", OperatorProfile.combineAdjacencyModes("SCAN(x)", null));
  }

  @Test
  void parameterBoundsResolvePerExecutionIntoTheTightestWindow() {
    try (InMemoryTables tables = tables()) {
      SourceRef lo = new SourceRef(0, 3, 1, 1, "$lo");
      SourceRef hi = new SourceRef(4, 7, 1, 5, "$hi");
      ScanRelTable.AdjacencyPlan plan =
          new ScanRelTable.AdjacencyPlan(
              key(tables, 2),
              TemporalAdjacencyBounds.of(true, 100, true, true, 500, false),
              List.of(
                  new ScanRelTable.ParameterBound(0, lo, true, false),
                  new ScanRelTable.ParameterBound(1, hi, false, true)));
      assertEquals(
          new TemporalAdjacencyBounds(151, 300),
          plan.resolve(ExecutionParameters.of(new Object[] {150L, 300L})));
      // The literal bounds are tighter on both sides; INT32 and DATE values arrive as Integer.
      assertEquals(
          new TemporalAdjacencyBounds(100, 499),
          plan.resolve(ExecutionParameters.of(new Object[] {7, 9_000})));
      assertEquals(
          TemporalAdjacencyBounds.EMPTY,
          plan.resolve(ExecutionParameters.of(new Object[] {400L, 200L})));
      // A null parameter leaves its side to the literal bounds; the conjunct keeps no row anyway.
      assertEquals(
          new TemporalAdjacencyBounds(100, 200),
          plan.resolve(ExecutionParameters.of(new Object[] {null, 200L})));
      assertEquals(
          TemporalAdjacencyBounds.EMPTY,
          plan.resolve(ExecutionParameters.of(new Object[] {Long.MAX_VALUE, 200L})));
      assertThrows(IllegalStateException.class, () -> plan.resolve(ExecutionParameters.NONE));
    }
  }

  @Test
  void theExplainLineNamesThePlannedProperty() {
    MemoryGovernor derived = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (InMemoryTables tables = tables();
        MemoryScope storeScope = MemoryScope.create("temporal-explain", ScopeRole.QUERY);
        TemporalAdjacencyStore store = new TemporalAdjacencyStore(derived, storeScope, true)) {
      RelTableSource rels = tables.relTable("E");
      NodeTableSource nodes = tables.nodeTable("N");
      ScanNodeTable scan =
          new ScanNodeTable(
              0,
              "a",
              List.of(
                  new ScanNodeTable.TableScan(
                      nodes, List.of(NodeTableSource.INTERNAL_ID_COLUMN_ID), Map.of())),
              0);
      for (boolean planned : new boolean[] {true, false}) {
        ScanRelTable extend =
            new ScanRelTable(
                1,
                scan,
                "r",
                "FWD",
                List.of(
                    new ScanRelTable.RelScan(
                        rels,
                        RelDirection.FWD,
                        nodes.tableId(),
                        List.of(0, 1, 2),
                        planned
                            ? new ScanRelTable.AdjacencyPlan(
                                key(tables, 2), TemporalAdjacencyBounds.ALL)
                            : null)),
                new DataPos(0, 0),
                1,
                new int[] {0, 1},
                List.of(),
                false,
                Set.of(),
                store);
        assertEquals(
            planned, extend.describe().contains(" adjacency=REBUILT(ts)"), extend.describe());
      }
    }
  }
}
