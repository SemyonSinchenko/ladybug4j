package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.foreign.MemorySegment;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Batched CSR header decode reads only the header pages a bound batch touches, neighbor IDs decode
 * once per examined relationship row, and an unmasked range count reads header pages only.
 */
class CsrHeaderAccessTest {

  private MemoryScope scope;
  private MemoryGovernor governor;
  private CsrFixtures.Opened opened;
  private CsrGroup group;
  private long[] headerOffsets;
  private long[] headerLengths;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("csr-header-access", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    opened = CsrFixtures.open("csr-scan-db", "knows");
    group = opened.table().directionData(RelDirection.FWD).groups().get(0);
    headerOffsets = ReferenceDecoder.values(opened.file(), group.offsetChunk(), 8, false);
    headerLengths = ReferenceDecoder.values(opened.file(), group.lengthChunk(), 8, false);
  }

  @AfterEach
  void close() {
    opened.close();
    scope.close();
  }

  /** The file page holding value {@code position} of a chunk's single-codec segment chain. */
  private static int pageOf(StorageMetadata.ColumnChunk chunk, long position, int width) {
    long start = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      if (position < start + segment.numValues()) {
        Codec codec =
            Codec.open(
                segment.metadata().compression().compressionCode(),
                width,
                false,
                segment.metadata(),
                "test");
        long perPage = codec.numValuesPerPage(NativeFormat.PAGE_SIZE);
        return segment.metadata().pageRange().startPageIdx() + (int) ((position - start) / perPage);
      }
      start += segment.numValues();
    }
    throw new AssertionError("position " + position + " outside the chunk");
  }

  private long listStart(int node) {
    return node == 0 ? 0 : headerOffsets[node - 1];
  }

  /** The distinct header pages and neighbor pages a full expansion of {@code nodes} must read. */
  private int expectedPages(int[] nodes, boolean dense) {
    Set<Integer> pages = new HashSet<>();
    if (dense) {
      int first = nodes[0];
      int last = nodes[nodes.length - 1];
      for (int node = Math.max(0, first - 1); node <= last; node++) {
        pages.add(pageOf(group.offsetChunk(), node, 8));
      }
      for (int node = first; node <= last; node++) {
        pages.add(pageOf(group.lengthChunk(), node, 8));
      }
    } else {
      for (int node : nodes) {
        if (node > 0) {
          pages.add(-1 - pageOf(group.offsetChunk(), node - 1, 8));
        }
        pages.add(-1 - pageOf(group.offsetChunk(), node, 8));
        pages.add(-1 - pageOf(group.lengthChunk(), node, 8));
      }
      Set<Integer> header = new HashSet<>();
      for (int page : pages) {
        header.add(-1 - page);
      }
      pages = header;
    }
    StorageMetadata.ColumnChunk neighbors = group.chunks().get(0);
    for (int node : nodes) {
      for (long row = listStart(node); row < listStart(node) + headerLengths[node]; row++) {
        pages.add(pageOf(neighbors, row, 8));
      }
    }
    return pages.size();
  }

  private ValueVector bound(DataChunk chunk, int[] nodes) {
    ValueVector ids =
        ValueVector.allocate(
            VectorLayout.internalId(), chunk.capacity(), chunk.state(), governor, scope);
    chunk.setVector(0, ids);
    chunk.reset(nodes.length);
    for (int i = 0; i < nodes.length; i++) {
      ids.setId(i, new InternalId(opened.table().srcTableId(), nodes[i]));
    }
    return ids;
  }

  private ScanMetrics.Snapshot expand(int[] nodes, SemiMask mask) {
    TestPageCaches.coldStart(opened.cache());
    try (RelTableScanState scan =
            opened
                .table()
                .scan(
                    opened.file().acquireReadSnapshot(),
                    RelDirection.FWD,
                    List.of(0),
                    mask,
                    null,
                    governor,
                    scope);
        DataChunk boundChunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      out.setVector(
          0,
          ValueVector.allocate(
              VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
      scan.init(bound(boundChunk, nodes));
      while (scan.next(out) >= 0) {
        // Drain every batch; the counters are compared afterwards.
      }
      return scan.metrics().snapshot();
    }
  }

  @Test
  void denseBoundBatchReadsEachTouchedHeaderPageOnce() {
    int[] nodes = new int[Limits.DEFAULT_VECTOR_CAPACITY];
    for (int i = 0; i < nodes.length; i++) {
      nodes[i] = 500 + i;
    }
    ScanMetrics.Snapshot metrics = expand(nodes, null);
    assertEquals(expectedPages(nodes, true), metrics.pagesRead());
    long children = 0;
    for (int node : nodes) {
      children += headerLengths[node];
    }
    assertEquals(children, metrics.childrenEmitted());
    // One contiguous window: offsets [first - 1, last] plus lengths [first, last], not 2-3 header
    // values per bound parent.
    assertEquals((nodes.length + 1) + nodes.length + children, metrics.valuesDecoded());
  }

  @Test
  void sparseBoundBatchReadsOnlyThePagesOfItsParents() {
    int[] nodes = {3, 1100, 2300, 3050};
    ScanMetrics.Snapshot metrics = expand(nodes, null);
    assertEquals(expectedPages(nodes, false), metrics.pagesRead());
    long children = 0;
    for (int node : nodes) {
      children += headerLengths[node];
    }
    assertEquals(3L * nodes.length + children, metrics.valuesDecoded());
  }

  @Test
  void neighborIdsDecodeOnceUnderAMask() {
    int node = 8;
    assertEquals(2047, headerLengths[node]);
    long[] neighbors = ReferenceDecoder.values(opened.file(), group.chunks().get(0), 8, false);
    long excluded = neighbors[(int) listStart(node)];
    SemiMask mask = TestSemiMasks.create(3100);
    mask.enable();
    mask.maskRange(0, excluded);
    mask.maskRange(excluded + 1, 3100);
    ScanMetrics.Snapshot metrics = expand(new int[] {node}, mask);
    long examined =
        metrics.childrenEmitted()
            + metrics.rowsDroppedByNeighborMask()
            + metrics.rowsDroppedByVisibility();
    assertEquals(headerLengths[node], examined);
    assertTrue(metrics.rowsDroppedByNeighborMask() > 0);
    // The first node window's headers (offsets from the node before it and one
    // length per node), then each examined row's neighbor exactly once.
    int window = Math.min(RelTableScanState.NODE_WINDOW_MIN, headerOffsets.length - node);
    assertEquals((window + 1) + window + examined, metrics.valuesDecoded());
  }

  @Test
  void everyScanOfAGroupSharesItsDecodedSegments() {
    assertEquals(null, group.segmentCache().get(0), "no scan opened the group yet");
    int[] nodes = {3, 1100};
    ScanMetrics.Snapshot first = expand(nodes, null);
    List<Column.Segment> neighbors = group.segmentCache().get(0);
    assertTrue(neighbors != null && !neighbors.isEmpty(), "the first scan built them");
    ScanMetrics.Snapshot second = expand(nodes, null);
    assertTrue(neighbors == group.segmentCache().get(0), "a later scan reuses the same segments");
    assertEquals(first.valuesDecoded(), second.valuesDecoded());
    assertEquals(first.childrenEmitted(), second.childrenEmitted());
    try (PagePins one = new PagePins(opened.cache(), 4, new ScanMetrics());
        PagePins two = new PagePins(opened.cache(), 4, new ScanMetrics())) {
      Column offsets = group.openOffsetColumn(one, new ScanMetrics());
      Column lengths = group.openLengthColumn(two, new ScanMetrics());
      assertTrue(
          offsets.segmentsView().getFirst()
              == group.openOffsetColumn(two, new ScanMetrics()).segmentsView().getFirst(),
          "header columns share their segments across scans");
      assertTrue(offsets.segmentsView().getFirst() != lengths.segmentsView().getFirst());
    }
  }

  @Test
  void unmaskedCountReadsOnlyHeaderPages() {
    Set<Integer> headerPages = new HashSet<>();
    for (int node = 0; node < headerOffsets.length; node++) {
      headerPages.add(pageOf(group.offsetChunk(), node, 8));
      headerPages.add(pageOf(group.lengthChunk(), node, 8));
    }
    long expected = 0;
    for (long length : headerLengths) {
      expected += length;
    }
    TestPageCaches.coldStart(opened.cache());
    try (RelTableScanState scan =
        opened
            .table()
            .scan(
                opened.file().acquireReadSnapshot(),
                RelDirection.FWD,
                List.of(0, 1, 2),
                governor,
                scope)) {
      assertTrue(!group.visibility().tracksAnyRow());
      assertEquals(expected, scan.count(0, headerOffsets.length));
      assertEquals(headerPages.size(), scan.metrics().pagesRead());
      // Repeated counts are served from the shared cache: no further file reads.
      for (int i = 0; i < 10; i++) {
        assertEquals(expected, scan.count(0, headerOffsets.length));
      }
      assertEquals(headerPages.size(), scan.metrics().pagesRead());
      assertEquals(headerLengths[8], scan.degree(8));
    }
  }

  @Test
  void aCountOverValidatedHeadersReadsOnlyLengthPages() {
    Set<Integer> lengthPages = new HashSet<>();
    for (int node = 0; node < headerOffsets.length; node++) {
      lengthPages.add(pageOf(group.lengthChunk(), node, 8));
    }
    long expected = 0;
    for (long length : headerLengths) {
      expected += length;
    }
    // A partial range validates no whole window, so it leaves the group unmarked.
    assertEquals(headerLengths[3] + headerLengths[4], countInNewScan(3, 5, false));
    assertTrue(!group.headerWindowsValidated(0, headerOffsets.length));
    assertEquals(expected, countInNewScan(0, headerOffsets.length, false));
    assertTrue(group.headerWindowsValidated(0, headerOffsets.length));
    // The headers passed once; a cold count now decodes lengths only.
    assertEquals(expected, countInNewScan(0, headerOffsets.length, true));
    assertEquals(headerLengths[3] + headerLengths[4], countInNewScan(3, 5, false));
    TestPageCaches.coldStart(opened.cache());
    try (RelTableScanState scan =
        opened
            .table()
            .scan(
                opened.file().acquireReadSnapshot(),
                RelDirection.FWD,
                List.of(0, 1, 2),
                governor,
                scope)) {
      assertEquals(expected, scan.count(0, headerOffsets.length));
      assertEquals(lengthPages.size(), scan.metrics().pagesRead());
    }
  }

  private long countInNewScan(long start, long endExclusive, boolean coldStart) {
    if (coldStart) {
      TestPageCaches.coldStart(opened.cache());
    }
    try (RelTableScanState scan =
        opened
            .table()
            .scan(
                opened.file().acquireReadSnapshot(),
                RelDirection.FWD,
                List.of(0, 1, 2),
                governor,
                scope)) {
      return scan.count(start, endExclusive);
    }
  }

  @Test
  void unmaskedDegreesReadOnlyHeaderPages() {
    Set<Integer> headerPages = new HashSet<>();
    for (int node = 0; node < headerOffsets.length; node++) {
      headerPages.add(pageOf(group.offsetChunk(), node, 8));
      headerPages.add(pageOf(group.lengthChunk(), node, 8));
    }
    int nodes = headerOffsets.length;
    MemorySegment out = MemorySegment.ofArray(new byte[(nodes + 1) * 8]);
    TestPageCaches.coldStart(opened.cache());
    try (RelTableScanState scan =
        opened
            .table()
            .scan(
                opened.file().acquireReadSnapshot(),
                RelDirection.FWD,
                List.of(0, 1, 2),
                governor,
                scope)) {
      assertTrue(!group.visibility().tracksAnyRow());
      scan.degrees(0, nodes, out);
      for (int node = 0; node < nodes; node++) {
        assertEquals(
            headerLengths[node], out.getAtIndex(NativeLayouts.LE_LONG, node), "node " + node);
      }
      assertEquals(headerPages.size(), scan.metrics().pagesRead());
      // A range starting inside the group writes its first node at index 0.
      scan.degrees(3, 5, out);
      for (int i = 0; i < 5; i++) {
        assertEquals(headerLengths[3 + i], out.getAtIndex(NativeLayouts.LE_LONG, i));
      }
      assertThrows(FormatException.class, () -> scan.degrees(-1, 5, out));
    }
  }

  /** The neighbor offsets a sparse expansion of {@code nodes} emits, in parent order. */
  private long[] expandNeighbors(int[] nodes) {
    long[] out = new long[(int) totalChildren(nodes)];
    int filled = 0;
    try (RelTableScanState scan =
            opened
                .table()
                .scan(
                    opened.file().acquireReadSnapshot(),
                    RelDirection.FWD,
                    List.of(0),
                    null,
                    null,
                    governor,
                    scope);
        DataChunk boundChunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      chunk.setVector(
          0,
          ValueVector.allocate(
              VectorLayout.internalId(), chunk.capacity(), chunk.state(), governor, scope));
      scan.init(bound(boundChunk, nodes));
      int count;
      while ((count = scan.next(chunk)) >= 0) {
        for (int row = 0; row < count; row++) {
          out[filled++] = chunk.vector(0).getId(row).offset();
        }
      }
    }
    assertEquals(out.length, filled);
    return out;
  }

  private long totalChildren(int[] nodes) {
    long children = 0;
    for (int node : nodes) {
      if (node < headerLengths.length) {
        children += headerLengths[node];
      }
    }
    return children;
  }

  private long[] referenceNeighbors(int[] nodes) {
    long[] neighbors = ReferenceDecoder.values(opened.file(), group.chunks().get(0), 8, false);
    long[] out = new long[(int) totalChildren(nodes)];
    int filled = 0;
    for (int node : nodes) {
      if (node < headerLengths.length) {
        for (long row = listStart(node); row < listStart(node) + headerLengths[node]; row++) {
          out[filled++] = neighbors[(int) row];
        }
      }
    }
    return out;
  }

  /**
   * Sparse bound nodes across the header pages: node 0 and the nodes on each side of a page edge.
   */
  private int[] sparseNodesWithPageEdges() {
    List<Integer> nodes = new java.util.ArrayList<>();
    nodes.add(0);
    for (int node = 1; node < headerOffsets.length; node++) {
      boolean offsetEdge =
          pageOf(group.offsetChunk(), node - 1, 8) != pageOf(group.offsetChunk(), node, 8);
      boolean lengthEdge =
          pageOf(group.lengthChunk(), node - 1, 8) != pageOf(group.lengthChunk(), node, 8);
      if (offsetEdge || lengthEdge) {
        nodes.add(node - 1);
        nodes.add(node);
      } else if (node % 11 == 0) {
        nodes.add(node);
      }
    }
    int[] out = nodes.stream().distinct().sorted().mapToInt(Integer::intValue).toArray();
    return java.util.Arrays.copyOf(out, Math.min(out.length, Limits.DEFAULT_VECTOR_CAPACITY));
  }

  @Test
  void sparseBoundBatchGathersHeadersWithOnePinPerPageRun() {
    int[] nodes = sparseNodesWithPageEdges();
    ScanMetrics.Snapshot metrics = expand(nodes, null);
    int stored = 0;
    for (int node : nodes) {
      stored += node < headerOffsets.length ? 1 : 0;
    }
    // Node 0 has no start value to read.
    assertEquals(3L * stored - 1 + totalChildren(nodes), metrics.valuesDecoded());
    // One pin per run of positions in one page, not one per header value: far fewer pins than
    // the 3 * stored a per-value read takes.
    assertTrue(
        metrics.pagePins() <= 4L * expectedPages(nodes, false),
        "pins " + metrics.pagePins() + " for " + stored + " stored parents");
    assertTrue(metrics.pagePins() < stored, "pins " + metrics.pagePins());
  }

  @Test
  void sparseBoundBatchEmitsTheReferenceNeighborsAcrossPageEdges() {
    int[] nodes = sparseNodesWithPageEdges();
    assertArrayEquals(referenceNeighbors(nodes), expandNeighbors(nodes));
  }

  @Test
  void sparseBoundBatchOfOneHeaderPageMatchesTheReference() {
    int[] nodes = {0, 7, 14, 21, 28, 35};
    assertArrayEquals(referenceNeighbors(nodes), expandNeighbors(nodes));
  }
}
