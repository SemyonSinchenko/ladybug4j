package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Spec "Range-bounded expansion": an extend that reads through a temporal adjacency returns the
 * plain extend's rows in the plain extend's order, with the same owned predicates, over in-memory
 * tables and native CSR fixtures: ties, nulls, deleted and hidden edges, parallel edges, both
 * directions, empty lists, lists longer than a batch, windows below, inside, above and across the
 * data, inclusive and exclusive bounds, one-sided bounds, and every supported type. Edges outside
 * the window are never decoded and are counted as skipped.
 */
class RangeBoundedScanTest {

  private MemoryScope scope;
  private MemoryGovernor governor;
  private TemporalAdjacencyStore store;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("range-bounded-scan", ScopeRole.QUERY);
    governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    store = new TemporalAdjacencyStore(governor, scope, true);
  }

  @AfterEach
  void close() {
    store.close();
    scope.close();
    assertEquals(0, governor.outstandingBytes(), "temporal adjacency bytes after close");
  }

  /** The windows of a column whose values lie in {@code [low, high]}. */
  private static List<TemporalAdjacencyBounds> windows(long low, long high) {
    long span = high - low;
    List<TemporalAdjacencyBounds> windows = new ArrayList<>();
    windows.add(TemporalAdjacencyBounds.of(true, low - 100, true, true, low - 1, true));
    windows.add(
        TemporalAdjacencyBounds.of(
            true, low + span / 3, true, true, low + span / 3 + span / 50, false));
    windows.add(
        TemporalAdjacencyBounds.of(true, low + span / 10, false, true, high - span / 10, true));
    windows.add(TemporalAdjacencyBounds.of(true, high + 1, true, false, 0, false));
    windows.add(TemporalAdjacencyBounds.of(true, low - 1, true, true, high + 1, true));
    windows.add(TemporalAdjacencyBounds.of(true, low + span / 2, false, false, 0, false));
    windows.add(TemporalAdjacencyBounds.of(false, 0, false, true, low + span / 4, false));
    windows.add(TemporalAdjacencyBounds.of(true, low + span / 2, true, true, low + span / 2, true));
    windows.add(TemporalAdjacencyBounds.of(true, low, true, true, low, true));
    windows.add(TemporalAdjacencyBounds.of(true, high, false, true, high, true));
    windows.add(TemporalAdjacencyBounds.ALL);
    windows.add(TemporalAdjacencyBounds.EMPTY);
    return windows;
  }

  /**
   * Compares the range-bounded and the plain extend of {@code nodes} over {@code column} for every
   * window, with and without a second owned predicate; returns the edges skipped in total.
   */
  private long compare(
      RelTableSource source,
      ReadSnapshot snapshot,
      RelDirection direction,
      List<Integer> projection,
      int column,
      long low,
      long high,
      long[] nodes,
      boolean everyNodeRanged) {
    int slot = projection.indexOf(column);
    TemporalAdjacencyKey key = new TemporalAdjacencyKey(source.relTableId(), direction, column);
    int width = TemporalAdjacencyFixtures.width(source, column);
    long skipped = 0;
    for (TemporalAdjacencyBounds bounds : windows(low, high)) {
      for (boolean evenIds : new boolean[] {false, true}) {
        TemporalAdjacencyFixtures.WindowFilter filter =
            new TemporalAdjacencyFixtures.WindowFilter(slot, width, bounds, evenIds);
        ScanMetrics plainMetrics = new ScanMetrics();
        List<String> plain =
            TemporalAdjacencyFixtures.extend(
                source,
                snapshot,
                direction,
                projection,
                filter,
                null,
                nodes,
                governor,
                scope,
                plainMetrics);
        ScanMetrics rangedMetrics = new ScanMetrics();
        List<String> ranged;
        try (TemporalAdjacencyWindow window = new TemporalAdjacencyWindow(bounds, 0, 1)) {
          store.attach(key, source, snapshot, () -> {}, window);
          assertEquals(TemporalAdjacencyWindow.REBUILT, window.accessPath());
          ranged =
              TemporalAdjacencyFixtures.extend(
                  source,
                  snapshot,
                  direction,
                  projection,
                  filter,
                  window,
                  nodes,
                  governor,
                  scope,
                  rangedMetrics);
        }
        String what = source.tableName() + " " + direction + " column " + column + " " + bounds;
        assertEquals(plain, ranged, what + (evenIds ? " with a second predicate" : ""));
        if (!evenIds) {
          // Each committed edge the plain extend's window dropped was either skipped through the
          // structure or, in a node read whole, dropped by the same predicate.
          assertEquals(
              plainMetrics.rowsDroppedByPredicates(),
              rangedMetrics.adjacencyEdgesSkipped() + rangedMetrics.rowsDroppedByPredicates(),
              what);
          if (everyNodeRanged) {
            // No edge outside the window reached the predicate, so none was decoded.
            assertEquals(0, rangedMetrics.rowsDroppedByPredicates(), what);
          }
        }
        skipped += rangedMetrics.adjacencyEdgesSkipped();
      }
    }
    return skipped;
  }

  @Test
  void inMemoryRangeBoundedExtendsEqualThePlainExtendForEveryTypeAndDirection() {
    try (InMemoryTables tables = TemporalAdjacencyFixtures.tables()) {
      RelTableSource source = tables.relTable("E");
      long[] nodes = TemporalAdjacencyFixtures.allNodes();
      long[][] domains = {
        {TemporalAdjacencyFixtures.TS, 1_000_000, 1_000_999},
        {TemporalAdjacencyFixtures.DAY, 19_000, 19_199},
        {TemporalAdjacencyFixtures.SMALL, -250, 249},
        {TemporalAdjacencyFixtures.WEIGHT, 0, 49},
        {TemporalAdjacencyFixtures.TS_MS, 1_699_999_900_001L, 1_700_000_000_000L}
      };
      for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
        for (long[] domain : domains) {
          int column = (int) domain[0];
          List<Integer> projection = List.of(0, 1, column, TemporalAdjacencyFixtures.NOTE);
          long skipped =
              compare(
                  source,
                  InMemoryReads.snapshot(),
                  direction,
                  projection,
                  column,
                  domain[1],
                  domain[2],
                  nodes,
                  true);
          assertTrue(skipped > 0, direction + " column " + column);
        }
      }
    }
  }

  @Test
  void aNodeWithMoreInRangeEdgesThanTheScratchLimitReadsItsWholeList() {
    int hub = TemporalAdjacencyWindow.POSITION_LIMIT + 300;
    io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog schema =
        new io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog()
            .node(
                "N",
                "id",
                io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property(
                    "id",
                    io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.StoredDirections
                    .FWD,
                io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity.MANY,
                io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity.MANY,
                io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property(
                    "v",
                    io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId.INT64));
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", 0L, 1L);
    for (int i = 0; i < hub; i++) {
      builder.edge("E", 0, i % 2, (long) ((i * 31) % 1000));
    }
    builder.edge("E", 1, 0, 5L);
    try (InMemoryTables tables = builder.build()) {
      RelTableSource source = tables.relTable("E");
      long skipped =
          compare(
              source,
              InMemoryReads.snapshot(),
              RelDirection.FWD,
              List.of(0, 1, 2),
              2,
              0,
              999,
              new long[] {0, 1},
              false);
      assertTrue(skipped > 0);
    }
  }

  @Test
  void nativeKnowsFixtureMatchesInBothDirectionsOverTimestampAndInt64() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      long[] nodes = new long[(int) table.boundRowCount(RelDirection.FWD)];
      for (int i = 0; i < nodes.length; i++) {
        nodes[i] = i;
      }
      // ts = 2020-01-(index % 28 + 1) 00:00:(index % 60) in microseconds; w = 1000 + index.
      long january = 1_577_836_800_000_000L;
      long lastTs = january + 27 * 86_400_000_000L + 59_000_000L;
      for (RelDirection direction : table.storedDirections()) {
        assertTrue(
            compare(
                    table,
                    TestReads.snapshot(table),
                    direction,
                    List.of(0, 1, 4, 3),
                    4,
                    january,
                    lastTs,
                    nodes,
                    false)
                > 0);
        assertTrue(
            compare(
                    table,
                    TestReads.snapshot(table),
                    direction,
                    List.of(0, 1, 2),
                    2,
                    1000,
                    7158,
                    nodes,
                    false)
                > 0);
      }
    }
  }

  @Test
  void nativeDeletedEdgesAreNeverReadThroughTheStructure() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-deletes-db", "dr")) {
      RelTable table = opened.table();
      for (RelDirection direction : table.storedDirections()) {
        long[] nodes = new long[(int) table.boundRowCount(direction)];
        for (int i = 0; i < nodes.length; i++) {
          nodes[i] = i;
        }
        compare(
            table, TestReads.snapshot(table), direction, List.of(0, 1, 2), 2, 0, 2000, nodes, true);
      }
    }
  }

  @Test
  void nativeNullsHiddenRowsAndGapsMatch(@TempDir Path dir) {
    long[][] lists = {{}, {1, 2, 3, 4, 5, 6, 7, 8}, {0}, {}, {3, 3, 3, 1, 2}, {}};
    SyntheticCsrTable.Builder builder =
        SyntheticCsrTable.relationship("windowed", 21, 2, 3)
            .direction(RelDirection.FWD, lists)
            .rows(6, 10)
            .gaps(RelDirection.FWD, 2)
            .property("w", SyntheticScanTable.INT64_TYPE)
            .hideRows(RelDirection.FWD, 3, 12)
            .nextRelOffset(100);
    for (int row = 0; row < 40; row += 3) {
      builder.propertyNull(row);
    }
    try (SyntheticCsrTable.Built built = builder.build(dir)) {
      RelTable table = built.open().tables().get(0);
      compare(
          table,
          TestReads.snapshot(table),
          RelDirection.FWD,
          List.of(0, 1, 2),
          2,
          0,
          40,
          new long[] {0, 1, 2, 3, 4, 5, 4, 1},
          true);
    }
  }

  @Test
  void aStructureThatDoesNotMatchTheNodesListFailsAsAFormatError() {
    try (InMemoryTables first = TemporalAdjacencyFixtures.tables();
        InMemoryTables other =
            InMemoryTables.builder(
                    new io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog()
                        .node(
                            "N",
                            "id",
                            io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog
                                .property(
                                    "id",
                                    io.github.semyonsinchenko.ladybug4j.common.contract.Types
                                        .LogicalTypeId.INT64))
                        .rel(
                            "E",
                            "N",
                            "N",
                            io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog
                                .property(
                                    "ts",
                                    io.github.semyonsinchenko.ladybug4j.common.contract.Types
                                        .LogicalTypeId.TIMESTAMP)))
                .column("N", "id", 0L, 1L)
                .edge("E", 1, 0, 1_000_500L)
                .build()) {
      // A structure built over another table's CSR rows: its positions leave node 1's list.
      RelTableSource source = first.relTable("E");
      RelTableSource stranger = other.relTable("E");
      TemporalAdjacencyKey key = new TemporalAdjacencyKey(source.relTableId(), RelDirection.FWD, 2);
      try (TemporalAdjacencyWindow window =
          new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL, 0, 1)) {
        store.attach(key, source, InMemoryReads.snapshot(), () -> {}, window);
        assertTrue(window.isAttached());
        FormatException failure =
            assertThrows(
                FormatException.class,
                () ->
                    TemporalAdjacencyFixtures.extend(
                        stranger,
                        InMemoryReads.snapshot(),
                        RelDirection.FWD,
                        List.of(0, 1, 2),
                        null,
                        window,
                        new long[] {1},
                        governor,
                        scope,
                        new ScanMetrics()));
        assertTrue(failure.getMessage().contains("leave its CSR list"), failure.getMessage());
      }
    }
  }

  @Test
  void aDetachedWindowReadsEveryEdge() {
    try (InMemoryTables tables = TemporalAdjacencyFixtures.tables();
        TemporalAdjacencyWindow window =
            new TemporalAdjacencyWindow(
                TemporalAdjacencyBounds.of(true, 1_000_100, true, true, 1_000_200, true), 0, 1)) {
      RelTableSource source = tables.relTable("E");
      ScanMetrics metrics = new ScanMetrics();
      List<String> detached =
          TemporalAdjacencyFixtures.extend(
              source,
              InMemoryReads.snapshot(),
              RelDirection.FWD,
              List.of(0, 1, 2),
              null,
              window,
              TemporalAdjacencyFixtures.allNodes(),
              governor,
              scope,
              metrics);
      List<String> plain =
          TemporalAdjacencyFixtures.extend(
              source,
              InMemoryReads.snapshot(),
              RelDirection.FWD,
              List.of(0, 1, 2),
              null,
              null,
              TemporalAdjacencyFixtures.allNodes(),
              governor,
              scope,
              new ScanMetrics());
      assertFalse(window.isAttached());
      assertEquals(plain, detached);
      assertEquals(0, metrics.adjacencyEdgesSkipped());
    }
  }
}
