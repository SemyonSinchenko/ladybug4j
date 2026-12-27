package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Degree moments: sums and pairwise products equal those of the per-node degrees, directions with
 * different node-group counts stay aligned by node offset, hidden rows are not counted, and
 * cancellation or success leaves no pin or governor byte behind.
 */
class NodeDegreeMomentsTest {

  private MemoryScope scope;
  private MemoryGovernor governor;
  private OptimizerFixtures.Opened opened;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("node-degree-moments", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    opened = OptimizerFixtures.open(governor, scope, IndexCapabilities.defaults());
  }

  @AfterEach
  void close() {
    opened.close();
    scope.close();
  }

  @Test
  void knowsMomentsEqualThePerNodeDegrees() {
    RelTable knows = opened.relTables().get("knows");
    ReadSnapshot snapshot = opened.file().acquireReadSnapshot();
    NodeDegreeMoments moments =
        NodeDegreeMoments.compute(
            List.of(
                new NodeDegreeMoments.Source(knows, RelDirection.FWD, 0),
                new NodeDegreeMoments.Source(knows, RelDirection.BWD, 1)),
            2,
            snapshot,
            governor,
            scope);
    long persons = rowsOf(knows.srcTableId());
    long[][] degrees = new long[2][(int) persons];
    for (int node = 0; node < persons; node++) {
      degrees[0][node] = knows.degree(snapshot, TestReads.GOVERNOR, RelDirection.FWD, node);
      degrees[1][node] = knows.degree(snapshot, TestReads.GOVERNOR, RelDirection.BWD, node);
    }
    assertMoments(degrees, moments);
    assertBalanced(0, opened.file(), "knows");
  }

  /**
   * A forward direction over two node groups with hidden rows, and a backward direction over one:
   * offsets past the shorter direction count degree zero there, and hidden rows count nowhere. Slot
   * 2 repeats the forward direction, so its product with slot 0 is the sum of squared forward
   * degrees.
   */
  @Test
  @Timeout(120)
  void directionsOfDifferentLengthsStayAlignedAndHiddenRowsDoNotCount(@TempDir Path tempDir) {
    int sources = NativeFormat.NODE_GROUP_SIZE + 3000;
    int destinations = 1000;
    long[][] forward = new long[sources][];
    int[] backwardCounts = new int[destinations];
    for (int node = 0; node < sources; node++) {
      int degree = node == NativeFormat.NODE_GROUP_SIZE + 2100 ? 40 : node % 4;
      forward[node] = new long[degree];
      for (int k = 0; k < degree; k++) {
        forward[node][k] = (node + k) % destinations;
        backwardCounts[(int) forward[node][k]]++;
      }
    }
    long[][] backward = new long[destinations][];
    int[] filled = new int[destinations];
    for (int node = 0; node < destinations; node++) {
      backward[node] = new long[backwardCounts[node]];
    }
    for (int node = 0; node < sources; node++) {
      for (long target : forward[node]) {
        backward[(int) target][filled[(int) target]++] = node;
      }
    }
    long[] hidden = {1, 2050, 4000};
    try (SyntheticCsrTable.Built built =
        build(
            SyntheticCsrTable.relationship("aligned", 21, 2, 3)
                .direction(RelDirection.FWD, forward)
                .direction(RelDirection.BWD, backward)
                .hideRows(RelDirection.FWD, hidden),
            tempDir)) {
      RelTable table = built.open().tables().get(0);
      assertEquals(2, table.directionData(RelDirection.FWD).groups().size());
      assertEquals(1, table.directionData(RelDirection.BWD).groups().size());
      NodeDegreeMoments moments =
          NodeDegreeMoments.compute(
              List.of(
                  new NodeDegreeMoments.Source(table, RelDirection.FWD, 0),
                  new NodeDegreeMoments.Source(table, RelDirection.BWD, 1),
                  new NodeDegreeMoments.Source(table, RelDirection.FWD, 2)),
              3,
              built.file().acquireReadSnapshot(),
              governor,
              scope);
      long[][] degrees = new long[3][sources];
      long[] visibleForward = visibleDegrees(forward, hidden);
      for (int node = 0; node < sources; node++) {
        degrees[0][node] = visibleForward[node];
        degrees[2][node] = visibleForward[node];
      }
      for (int node = 0; node < destinations; node++) {
        degrees[1][node] = backward[node].length;
      }
      assertMoments(degrees, moments);
      assertBalanced(0, built.file(), "aligned");
    }
  }

  /**
   * A pass allocates its scan states and window scratch once per call: over one node group, 3,000
   * bound nodes and 100,000 allocate alike within a few objects, so nothing is allocated per node
   * or per header window.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void aPassAllocatesNothingPerNode(@TempDir Path tempDir) {
    long small = passBytes(tempDir.resolve("small"), 3_000);
    long large = passBytes(tempDir.resolve("large"), 100_000);
    // One-sided: a per-node object would add megabytes over the 97,000 extra nodes, while the
    // pass's fixed shells vary by a few hundred bytes either way between runs.
    assertTrue(
        large - small <= 128,
        "degree-moment pass allocates per node: "
            + small
            + " bytes per pass over 3,000 nodes, "
            + large
            + " over 100,000 (tolerance 128)");
  }

  private long passBytes(Path directory, int nodes) {
    long[][] lists = new long[nodes][];
    for (int node = 0; node < nodes; node++) {
      lists[node] = new long[node % 4];
      for (int k = 0; k < lists[node].length; k++) {
        lists[node][k] = (node + k) % 1000;
      }
    }
    try (SyntheticCsrTable.Built built =
        build(
            SyntheticCsrTable.relationship("pass", 21, 2, 3)
                .direction(RelDirection.FWD, lists)
                .rows(nodes, 1000),
            directory)) {
      RelTable table = built.open().tables().get(0);
      ReadSnapshot snapshot = built.file().acquireReadSnapshot();
      List<NodeDegreeMoments.Source> sources =
          List.of(new NodeDegreeMoments.Source(table, RelDirection.FWD, 0));
      long bytes =
          AllocationBudget.bytesPerIteration(
              2_000, 200, () -> NodeDegreeMoments.compute(sources, 1, snapshot, governor, scope));
      assertBalanced(0, built.file(), "allocation pass");
      return bytes;
    }
  }

  @Test
  void cancellationReturnsNothingAndReleasesEverything() {
    RelTable knows = opened.relTables().get("knows");
    ReadSnapshot snapshot = opened.file().acquireReadSnapshot();
    List<NodeDegreeMoments.Source> sources =
        List.of(new NodeDegreeMoments.Source(knows, RelDirection.FWD, 0));
    long baselineBytes = governor.outstandingBytes();
    MemoryScope cancelled = scope.createChild("cancelled", ScopeRole.WORKER);
    cancelled.close();
    CancellationException closed =
        assertThrows(
            CancellationException.class,
            () -> NodeDegreeMoments.compute(sources, 1, snapshot, governor, cancelled));
    assertEquals("degree moments: statistics scope closed", closed.getMessage());
    Thread.currentThread().interrupt();
    try {
      CancellationException interrupted =
          assertThrows(
              CancellationException.class,
              () -> NodeDegreeMoments.compute(sources, 1, snapshot, governor, scope));
      assertEquals("degree moments: statistics interrupted", interrupted.getMessage());
    } finally {
      Thread.interrupted();
    }
    assertBalanced(baselineBytes, opened.file(), "cancellation");
  }

  @Test
  void aSlotOutsideTheRangeIsRejected() {
    RelTable knows = opened.relTables().get("knows");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            NodeDegreeMoments.compute(
                List.of(new NodeDegreeMoments.Source(knows, RelDirection.FWD, 1)),
                1,
                opened.file().acquireReadSnapshot(),
                governor,
                scope));
  }

  private static void assertMoments(long[][] degrees, NodeDegreeMoments moments) {
    assertEquals(degrees.length, moments.slots());
    for (int a = 0; a < degrees.length; a++) {
      double sum = 0;
      for (long degree : degrees[a]) {
        sum += degree;
      }
      assertEquals(sum, moments.sum(a), "sum " + a);
      for (int b = 0; b < degrees.length; b++) {
        double product = 0;
        int nodes = Math.min(degrees[a].length, degrees[b].length);
        for (int node = 0; node < nodes; node++) {
          product += (double) degrees[a][node] * degrees[b][node];
        }
        assertEquals(product, moments.product(a, b), "product " + a + ", " + b);
      }
    }
  }

  /** Visible degrees of {@code lists} with group-relative data rows {@code hidden} invisible. */
  private static long[] visibleDegrees(long[][] lists, long[] hidden) {
    long[] degrees = new long[lists.length];
    for (int groupBase = 0; groupBase < lists.length; groupBase += NativeFormat.NODE_GROUP_SIZE) {
      long cursor = 0;
      int groupEnd = Math.min(lists.length, groupBase + NativeFormat.NODE_GROUP_SIZE);
      for (int node = groupBase; node < groupEnd; node++) {
        for (int k = 0; k < lists[node].length; k++) {
          boolean visible = true;
          for (long row : hidden) {
            visible &= row != cursor + k;
          }
          degrees[node] += visible ? 1 : 0;
        }
        cursor += lists[node].length;
      }
    }
    return degrees;
  }

  private static SyntheticCsrTable.Built build(SyntheticCsrTable.Builder builder, Path directory) {
    try {
      Files.createDirectories(directory);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return builder.build(directory);
  }

  private void assertBalanced(long baselineBytes, PageFile file, String where) {
    assertEquals(baselineBytes, governor.outstandingBytes(), where);
    assertEquals(TestPageCaches.CACHE_LEASES, file.outstandingLeases(), where);
    assertEquals(List.of(), file.drainLeakReports(), where);
  }

  private long rowsOf(long tableId) {
    for (NodeTable table : opened.nodeTables().values()) {
      if (table.tableId() == tableId) {
        return table.cardinality();
      }
    }
    throw new AssertionError("no node table " + tableId);
  }
}
