package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Differential comparison of the Java CSR reader against the committed reference adjacency of the
 * CSR fixture corpus: exact child order, neighbor and relationship internal IDs, degree helpers,
 * both directions, the 2,047/2,048/2,049 boundary, multi-node-group batches, and checkpointed
 * relationship deletes.
 */
class CsrScanDifferentialTest {

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("csr-differential-test", ScopeRole.QUERY);
    governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    for (DataChunk chunk : boundChunks) {
      chunk.close();
    }
    boundChunks.clear();
    scope.close();
  }

  private ValueVector boundVector(long tableId, long... offsets) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    ValueVector ids =
        ValueVector.allocate(
            VectorLayout.internalId(), chunk.capacity(), chunk.state(), governor, scope);
    chunk.setVector(0, ids);
    chunk.reset(offsets.length);
    for (int i = 0; i < offsets.length; i++) {
      ids.setId(i, new InternalId(tableId, offsets[i]));
    }
    // Keep the bound chunk reachable through the vector; the driver owns no vectors.
    boundChunks.add(chunk);
    return ids;
  }

  private final List<DataChunk> boundChunks = new ArrayList<>();

  private DataChunk outputFor(RelTable table, List<Integer> projection) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    boundChunks.add(chunk);
    for (int slot = 0; slot < projection.size(); slot++) {
      int columnId = projection.get(slot);
      VectorLayout layout;
      if (columnId == 0 || columnId == 1) {
        layout = VectorLayout.internalId();
      } else {
        layout =
            Column.layoutOf(
                table.columnType(columnId),
                table.tableName(),
                columnId,
                table.columnName(columnId));
      }
      chunk.setVector(
          slot, ValueVector.allocate(layout, chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  private static List<long[]> expected(String relation, String direction, int node) {
    Map<String, Object> manifest = (Map<String, Object>) CsrFixtures.manifest();
    Map<String, Object> databases = (Map<String, Object>) manifest.get("databases");
    Map<String, Object> scan = (Map<String, Object>) databases.get("csr-scan-db");
    Map<String, Object> adjacency = (Map<String, Object>) scan.get("adjacency");
    Map<String, Object> byRelation = (Map<String, Object>) adjacency.get(relation);
    Map<String, Object> byDirection = (Map<String, Object>) byRelation.get(direction);
    List<long[]> out = new ArrayList<>();
    for (Object groupValue : byDirection.values()) {
      for (Object nodeValue : (List<Object>) groupValue) {
        List<Object> entry = (List<Object>) nodeValue;
        if (((Number) entry.get(0)).intValue() == node) {
          for (Object child : (List<Object>) entry.get(1)) {
            List<Object> pair = (List<Object>) child;
            out.add(
                new long[] {
                  ((Number) pair.get(0)).longValue(), ((Number) pair.get(1)).longValue()
                });
          }
        }
      }
    }
    return out;
  }

  private static Map<String, Object> databaseFacts(String name) {
    Map<String, Object> manifest = (Map<String, Object>) CsrFixtures.manifest();
    Map<String, Object> databases = (Map<String, Object>) manifest.get("databases");
    return (Map<String, Object>) databases.get(name);
  }

  @Test
  void fwdHighDegreeListsMatchReferenceExactly() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      for (int node : new int[] {8, 10, 11}) {
        List<long[]> expected = expected("knows", "0", node);
        assertEquals(node == 8 ? 2047 : node == 10 ? 2048 : 2049, expected.size());
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1, 2), governor, scope)) {
          DataChunk out = outputFor(table, List.of(0, 1, 2));
          scan.init(boundVector(0, node));
          int compared = 0;
          long batchCount = 0;
          while (true) {
            int count = scan.next(out);
            if (count < 0) {
              break;
            }
            assertTrue(count <= 2048);
            batchCount++;
            assertEquals(1, scan.servedParentCount());
            assertEquals(0, scan.servedParentPositions()[0]);
            assertEquals(0, scan.prefixOffsets()[0]);
            assertEquals(count, scan.prefixOffsets()[1]);
            for (int i = 0; i < count; i++) {
              InternalId neighbor = out.vector(0).getId(i);
              InternalId rel = out.vector(1).getId(i);
              long[] expectedChild = expected.get(compared);
              assertEquals(0, neighbor.tableId());
              assertEquals(expectedChild[0], neighbor.offset());
              assertEquals(expectedChild[1], rel.offset());
              compared++;
            }
          }
          assertEquals(expected.size(), compared);
          assertEquals(expected.size() > 2048 ? 2 : 1, batchCount);
          assertEquals(batchCount, scan.metrics().morselsEmitted());
          assertEquals(expected.size(), scan.metrics().childrenEmitted());
          assertEquals(batchCount, scan.metrics().parentsServed());
          PackedChildSlices packed = out.state().packedSlices();
          assertNotNull(packed);
          assertEquals(1, packed.parentCount());
          assertEquals(0, packed.parentPosition(0));
          assertEquals(0, packed.parentChildStart(0));
          assertEquals(packed.childCount(), packed.parentChildCount(0));
          assertTrue(packed.childCount() <= 2048);
        }
      }
    }
  }

  @Test
  void degreeAndCountAreExactAndAgreeWithExpansion() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      assertEquals(
          0, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertEquals(
          1, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 1));
      assertEquals(
          2047, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 8));
      assertEquals(
          2048, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 10));
      assertEquals(
          2049, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 11));
      assertEquals(
          6144, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 9));
      assertEquals(
          1, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 3099));
      assertEquals(
          6144,
          table.count(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 9, 10));
    }
  }

  @Test
  void degreeAndCountReportStableDecodeAccounting() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      ScanMetrics first = new ScanMetrics();
      ScanMetrics second = new ScanMetrics();
      TestPageCaches.coldStart(opened.cache());
      assertEquals(
          2047,
          table.degree(
              TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 8, null, first));
      TestPageCaches.coldStart(opened.cache());
      assertEquals(
          2047,
          table.degree(
              TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 8, null, second));
      assertEquals(first.snapshot(), second.snapshot());
      assertTrue(first.pagesRead() > 0);
      assertTrue(first.valuesDecoded() > 0);

      ScanMetrics empty = new ScanMetrics();
      assertEquals(
          0,
          table.degree(
              TestReads.snapshot(table),
              TestReads.GOVERNOR,
              RelDirection.FWD,
              8,
              emptyMask(),
              empty));
      assertEquals(0, empty.pagesRead());
      assertEquals(1, empty.pagesSkipped(ScanMetrics.SkipReason.SEMI_MASK_EMPTY));

      ScanMetrics range = new ScanMetrics();
      assertEquals(
          6144,
          table.count(
              TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 9, 10, null, range));
      assertTrue(range.pagesRead() > 0);
    }
  }

  @Test
  void shortHeaderTailNodesAreEmpty() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkempty")) {
      RelTable table = opened.table();
      long tail = 100_000;
      assertEquals(
          0, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, tail));
      assertEquals(
          0,
          table.count(
              TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, tail, tail + 1));
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1));
        scan.init(boundVector(table.srcTableId(), tail));
        assertEquals(-1, scan.next(out));
        assertEquals(0, out.rowCount());
      }
    }
  }

  @Test
  void sparseBatchesMixingStoredAndShortHeaderTailNodesMatchTheDegrees() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkempty")) {
      RelTable table = opened.table();
      long[] nodes = {0, 40, 80, 120, 100_000, 100_400};
      long expected = 0;
      for (long node : nodes) {
        expected +=
            table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, node);
      }
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1));
        scan.init(boundVector(table.srcTableId(), nodes));
        long children = 0;
        int count;
        while ((count = scan.next(out)) >= 0) {
          children += count;
        }
        assertEquals(expected, children);
      }
    }
  }

  @Test
  void multiNodeGroupExpansionPublishesOrderedParents() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkrel")) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(
              TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1, 2), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1, 2));
        scan.init(boundVector(2, 0, 1023, 131072, 131075, 131079));
        int nextParent = 0;
        while (true) {
          int count = scan.next(out);
          if (count < 0) {
            break;
          }
          int[] parents = scan.servedParentPositions();
          long[] prefix = scan.prefixOffsets();
          assertEquals(parents.length + 1, prefix.length);
          assertEquals(0, prefix[0]);
          assertEquals(count, prefix[parents.length]);
          PackedChildSlices packed = out.state().packedSlices();
          assertNotNull(packed);
          assertEquals(parents.length, packed.parentCount());
          assertEquals(count, packed.childCount());
          for (int i = 0; i < parents.length; i++) {
            assertEquals(nextParent + i, parents[i]);
            assertEquals(nextParent + i, packed.parentPosition(i));
            assertEquals(i, packed.parentChildStart(i));
            assertEquals(1, packed.parentChildCount(i));
          }
          nextParent += parents.length;
        }
        assertEquals(5, nextParent);
      }
    }
  }

  @Test
  void packedSlicesFlattenToTheReferenceExpansion() {
    long[] nodes = {0, 1023, 131072, 131075, 131079};
    long[][] expected = {{1, 0}, {2, 1}, {3, 2}, {4, 3}, {0, 4}};
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkrel")) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1));
        scan.init(boundVector(2, nodes));
        int child = 0;
        while (true) {
          if (scan.next(out) < 0) {
            break;
          }
          PackedChildSlices packed = out.state().packedSlices();
          assertNotNull(packed);
          int row = 0;
          for (int parent = 0; parent < packed.parentCount(); parent++) {
            int boundPosition = packed.parentPosition(parent);
            assertEquals(1, packed.parentChildCount(parent));
            assertEquals(expected[boundPosition][0], out.vector(0).getId(row).offset());
            assertEquals(expected[boundPosition][1], out.vector(1).getId(row).offset());
            row++;
            child++;
          }
        }
        assertEquals(5, child);
      }
    }
  }

  @Test
  void duplicateBoundParentsAreServedOncePerOccurrence() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkrel")) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1));
        scan.init(boundVector(2, 0, 0));
        assertEquals(2, scan.next(out));
        assertArrayEquals(new int[] {0, 1}, scan.servedParentPositions());
        assertArrayEquals(new long[] {0, 1, 2}, scan.prefixOffsets());
        assertEquals(1, out.vector(0).getId(0).offset());
        assertEquals(1, out.vector(0).getId(1).offset());
        assertEquals(0, out.vector(1).getId(0).offset());
        assertEquals(0, out.vector(1).getId(1).offset());
        assertEquals(-1, scan.next(out));
      }
    }
  }

  @Test
  void projectionWithoutNeighborIdIsRejectedBeforeExpansion() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkrel")) {
      RelTable table = opened.table();
      FormatException failure =
          assertThrows(
              FormatException.class,
              () ->
                  table.scan(
                      TestReads.snapshot(table), RelDirection.FWD, List.of(1), governor, scope));
      assertTrue(failure.getMessage().contains("neighbor-ID"));
      assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
    }
  }

  @Test
  void unprojectedColumnsOpenNoPages() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      ScanMetrics.Snapshot plain = accountingFor(table, List.of(0, 1), 1);
      ScanMetrics.Snapshot property = accountingFor(table, List.of(0, 1, 2), 1);
      assertTrue(plain.pagesRead() > 0);
      assertTrue(
          property.pagesRead() > plain.pagesRead(),
          "projecting a property must open a property page");

      try (RelTableScanState unprojected =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1));
        unprojected.init(boundVector(0, 1));
        assertEquals(1, unprojected.next(out));
      }
    }
  }

  private ScanMetrics.Snapshot accountingFor(RelTable table, List<Integer> projection, long node) {
    TestPageCaches.coldStart(table.cache());
    try (RelTableScanState scan =
        table.scan(TestReads.snapshot(table), RelDirection.FWD, projection, governor, scope)) {
      DataChunk out = outputFor(table, projection);
      scan.init(boundVector(0, node));
      while (scan.next(out) >= 0) {
        // Drain one parent's list.
      }
      return scan.metrics().snapshot();
    }
  }

  @Test
  void zeroChildParentsAreOmittedFromThePackedBatch() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkrel")) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1));
        scan.init(boundVector(2, 0, 1, 1023));
        assertEquals(2, scan.next(out));
        assertArrayEquals(new int[] {0, 2}, scan.servedParentPositions());
        assertArrayEquals(new long[] {0, 1, 2}, scan.prefixOffsets());
        PackedChildSlices packed = out.state().packedSlices();
        assertEquals(2, packed.parentCount());
        assertEquals(0, packed.parentPosition(0));
        assertEquals(2, packed.parentPosition(1));
        assertTrue(scan.next(out) < 0);
      }
    }
  }

  @Test
  void indexedAndFlatBoundSelectionsPublishBoundDomainPositions() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkrel")) {
      RelTable table = opened.table();
      DataChunk out = outputFor(table, List.of(0, 1));

      DataChunk indexed = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      boundChunks.add(indexed);
      ValueVector indexedIds =
          ValueVector.allocate(
              VectorLayout.internalId(), indexed.capacity(), indexed.state(), governor, scope);
      indexed.setVector(0, indexedIds);
      indexed.reset(4);
      indexedIds.setId(1, new InternalId(2, 0));
      indexedIds.setId(3, new InternalId(2, 1023));
      SelectionVector indexedSelection =
          SelectionVector.indexed(new int[] {1, 3}, 4, governor, scope);
      indexed.setSelection(indexedSelection);
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
        scan.init(indexedIds);
        assertEquals(2, scan.next(out));
        assertArrayEquals(new int[] {1, 3}, scan.servedParentPositions());
        assertEquals(1, out.state().packedSlices().parentPosition(0));
        assertEquals(3, out.state().packedSlices().parentPosition(1));
        indexedSelection.close();

        DataChunk flat = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        boundChunks.add(flat);
        ValueVector flatIds =
            ValueVector.allocate(
                VectorLayout.internalId(), flat.capacity(), flat.state(), governor, scope);
        flat.setVector(0, flatIds);
        flat.reset(4);
        flatIds.setId(2, new InternalId(2, 0));
        flat.setFlatSingleValue(2);
        try (RelTableScanState flatScan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          flatScan.init(flatIds);
          assertEquals(1, flatScan.next(out));
          assertEquals(2, out.state().packedSlices().parentPosition(0));
        }
      }
    }
  }

  @Test
  void bitmaskIndexedAndAllBoundSelectionsExpandTheSameParents() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkrel")) {
      RelTable table = opened.table();
      int[] selected = {1, 3, 4};
      long[] domainOffsets = {1, 1023, 1, 0, 1, 0};

      ValueVector indexedIds = boundVector(2, domainOffsets);
      SelectionVector indexedSelection =
          SelectionVector.indexed(selected, domainOffsets.length, governor, scope);
      DataChunk indexedChunk = boundChunks.get(boundChunks.size() - 1);
      indexedChunk.setSelection(indexedSelection);
      indexedChunk.setCount(selected.length);
      Expansion indexed = expandAll(table, indexedIds);
      indexedSelection.close();

      // The production filter path: a BITMASK written in place through the chunk's writer.
      ValueVector bitmaskIds = boundVector(2, domainOffsets);
      DataChunk bitmaskChunk = boundChunks.get(boundChunks.size() - 1);
      java.lang.foreign.MemorySegment words =
          bitmaskChunk.selectionWriter().beginBitmask(domainOffsets.length);
      long word = 0;
      for (int position : selected) {
        word |= 1L << position;
      }
      words.set(java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, 0, word);
      bitmaskChunk.selectionWriter().publishBitmask();
      assertEquals(domainOffsets.length, bitmaskChunk.state().selection().domainCount());
      Expansion bitmask = expandAll(table, bitmaskIds);

      long[] denseOffsets = new long[selected.length];
      for (int i = 0; i < selected.length; i++) {
        denseOffsets[i] = domainOffsets[selected[i]];
      }
      Expansion all = expandAll(table, boundVector(2, denseOffsets));

      assertFalse(indexed.children().isEmpty());
      // Zero-child parents are omitted; nodes 0 and 1023 (positions 3 and 1) have children, and
      // parents are served in node-offset order.
      assertEquals(3, indexed.positions()[0]);
      assertEquals(1, indexed.positions()[indexed.positions().length - 1]);
      assertArrayEquals(indexed.positions(), bitmask.positions());
      assertEquals(indexed.children().size(), bitmask.children().size());
      assertEquals(indexed.children().size(), all.children().size());
      for (int i = 0; i < indexed.children().size(); i++) {
        assertArrayEquals(indexed.children().get(i), bitmask.children().get(i), "child " + i);
        assertArrayEquals(indexed.children().get(i), all.children().get(i), "child " + i);
      }
      int[] allAsSparse = new int[all.positions().length];
      for (int i = 0; i < allAsSparse.length; i++) {
        allAsSparse[i] = selected[all.positions()[i]];
      }
      assertArrayEquals(indexed.positions(), allAsSparse);
    }
  }

  private record Expansion(int[] positions, List<long[]> children) {}

  private Expansion expandAll(RelTable table, ValueVector bound) {
    try (RelTableScanState scan =
        table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
      DataChunk out = outputFor(table, List.of(0, 1));
      scan.init(bound);
      List<Integer> positions = new ArrayList<>();
      List<long[]> children = new ArrayList<>();
      int previousLast = -1;
      while (true) {
        int count = scan.next(out);
        if (count < 0) {
          break;
        }
        for (int position : scan.servedParentPositions()) {
          // A parent resumed across batches is reported again; record it once.
          if (positions.isEmpty() || position != previousLast) {
            positions.add(position);
          }
          previousLast = position;
        }
        for (int row = 0; row < count; row++) {
          children.add(
              new long[] {out.vector(0).getId(row).offset(), out.vector(1).getId(row).offset()});
        }
      }
      return new Expansion(positions.stream().mapToInt(Integer::intValue).toArray(), children);
    }
  }

  @Test
  void oneDirectionStorageAndCheckpointedDeletesAreHonored() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-direction-db", "fwd_only")) {
      RelTable table = opened.table();
      assertEquals(List.of(RelDirection.FWD), table.storedDirections());
      assertEquals(
          1, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertEquals(
          2, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 1));
    }
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-direction-db", "bwd_only")) {
      RelTable table = opened.table();
      assertEquals(List.of(RelDirection.BWD), table.storedDirections());
      assertEquals(
          0, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 0));
      assertEquals(
          0, table.count(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 0, 3));
      assertThrows(
          UnsupportedFeatureException.class,
          () ->
              table.scan(
                  TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope));
    }
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-deletes-db", "dr")) {
      RelTable table = opened.table();
      assertEquals(
          6, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertEquals(
          2, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 1));
      assertEquals(
          0, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 2));
      assertEquals(
          1, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 3));
    }
  }

  @Test
  void fwdOnlyExpansionMatchesExpectedLists() {
    Map<String, Object> expected = databaseFacts("csr-direction-db");
    Map<String, Object> fwdLists = (Map<String, Object>) expected.get("expectedFwdLists");
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-direction-db", "fwd_only")) {
      RelTable table = opened.table();
      for (Map.Entry<String, Object> entry : fwdLists.entrySet()) {
        long node = Long.parseLong(entry.getKey());
        List<long[]> actual = children(table, RelDirection.FWD, node);
        List<Object> expectedChildren = (List<Object>) entry.getValue();
        assertEquals(expectedChildren.size(), actual.size(), "node " + node);
        for (int i = 0; i < expectedChildren.size(); i++) {
          assertEquals(
              ((Number) expectedChildren.get(i)).longValue(),
              actual.get(i)[0],
              "node " + node + " child " + i);
        }
      }
    }
  }

  @Test
  void deletedExpansionMatchesExpectedLists() {
    Map<String, Object> expected = databaseFacts("csr-deletes-db");
    Map<String, Object> lists = (Map<String, Object>) expected.get("expectedLists");
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-deletes-db", "dr")) {
      RelTable table = opened.table();
      for (Map.Entry<String, Object> entry : lists.entrySet()) {
        long node = Long.parseLong(entry.getKey());
        List<long[]> actual = children(table, RelDirection.FWD, node);
        List<Object> expectedChildren = (List<Object>) entry.getValue();
        assertEquals(expectedChildren.size(), actual.size(), "node " + node);
        for (int i = 0; i < expectedChildren.size(); i++) {
          assertEquals(
              ((Number) expectedChildren.get(i)).longValue(),
              actual.get(i)[0],
              "node " + node + " child " + i);
        }
      }
    }
  }

  @Test
  void sameNodeSelfEdgeExpandsBothDirections() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      List<long[]> fwd = children(table, RelDirection.FWD, 6);
      List<long[]> bwd = children(table, RelDirection.BWD, 6);
      assertEquals(1, fwd.size());
      assertEquals(1, bwd.size());
      assertEquals(6, fwd.get(0)[0]);
      assertEquals(8, fwd.get(0)[1]);
      assertEquals(6, bwd.get(0)[0]);
      assertEquals(8, bwd.get(0)[1]);
      assertEquals(
          1, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 6));
      assertEquals(
          1, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 6));
    }
  }

  private List<long[]> children(RelTable table, RelDirection direction, long node) {
    try (RelTableScanState scan =
        table.scan(TestReads.snapshot(table), direction, List.of(0, 1), governor, scope)) {
      DataChunk out = outputFor(table, List.of(0, 1));
      scan.init(boundVector(0, node));
      long expectedNeighborTable =
          direction == RelDirection.FWD ? table.dstTableId() : table.srcTableId();
      List<long[]> children = new ArrayList<>();
      while (true) {
        int count = scan.next(out);
        if (count < 0) {
          break;
        }
        for (int row = 0; row < count; row++) {
          InternalId neighbor = out.vector(0).getId(row);
          InternalId relationship = out.vector(1).getId(row);
          assertEquals(expectedNeighborTable, neighbor.tableId());
          assertEquals(table.relTableId(), relationship.tableId());
          children.add(new long[] {neighbor.offset(), relationship.offset()});
        }
      }
      return children;
    }
  }

  @Test
  void projectedPropertiesAndNullsMatchOracle() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(
              TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1, 2, 3), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1, 2, 3));
        scan.init(boundVector(0, 1));
        assertEquals(1, scan.next(out));
        assertEquals(1000, out.vector(2).getLong(0));
        org.junit.jupiter.api.Assertions.assertEquals(
            "note-00000",
            new String(
                out.vector(3).utf8Bytes(0).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
                java.nio.charset.StandardCharsets.UTF_8));
        assertFalse(out.vector(3).isNull(0));
      }
    }
  }

  @Test
  void capturedOracleRowsMatchExpansion() {
    int compared = 0;
    compared +=
        compareCapturedOracleRows(
            "csr-scan-db",
            "knows",
            RelDirection.FWD,
            List.of(0, 1, 2, 3),
            "knows-fwd-",
            List.of("a.id", "e._ID", "b.id", "e.w", "e.note"));
    compared +=
        compareCapturedOracleRows(
            "csr-deletes-db",
            "dr",
            RelDirection.FWD,
            List.of(0, 1, 2),
            "dr-fwd-",
            List.of("a.id", "e._ID", "b.id", "e.w"));
    assertTrue(compared >= 6, "expected several captured lists, compared " + compared);
  }

  private int compareCapturedOracleRows(
      String database,
      String tableName,
      RelDirection direction,
      List<Integer> projection,
      String labelPrefix,
      List<String> expectedColumns) {
    Map<String, Object> facts = databaseFacts(database);
    List<Map<String, Object>> captures = (List<Map<String, Object>>) facts.get("captures");
    int compared = 0;
    try (CsrFixtures.Opened opened = CsrFixtures.open(database, tableName)) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), direction, projection, governor, scope)) {
        DataChunk out = outputFor(table, projection);
        for (Map<String, Object> capture : captures) {
          String label = (String) capture.get("label");
          String expectedFile = (String) capture.get("expectedRowsFile");
          List<Object> columns = (List<Object>) capture.get("columns");
          if (label == null
              || expectedFile == null
              || !label.startsWith(labelPrefix)
              || !columns.equals(expectedColumns)) {
            continue;
          }
          Map<String, Object> expected =
              (Map<String, Object>)
                  NodeScanFixtures.MiniJson.parse(CsrFixtures.root().resolve(expectedFile));
          List<Object> rows = (List<Object>) expected.get("rows");
          if (rows.isEmpty() || rows.size() > 8) {
            continue;
          }
          List<Object> first = (List<Object>) rows.get(0);
          long parent = Long.parseLong((String) first.get(0));
          scan.init(boundVector(table.srcTableId(), parent));
          int count = scan.next(out);
          assertEquals(rows.size(), count, label);
          for (int row = 0; row < count; row++) {
            List<Object> captured = (List<Object>) rows.get(row);
            assertEquals(parent, Long.parseLong((String) captured.get(0)), label);
            String[] relationship = ((String) captured.get(1)).split(":");
            assertEquals(Long.parseLong(relationship[1]), out.vector(1).getId(row).offset(), label);
            assertEquals(
                Long.parseLong((String) captured.get(2)), out.vector(0).getId(row).offset(), label);
            assertEquals(
                Long.parseLong((String) captured.get(3)), out.vector(2).getLong(row), label);
            if (captured.size() > 4) {
              String note = (String) captured.get(4);
              if (note == null || note.isEmpty()) {
                assertTrue(out.vector(3).isNull(row), label + " row " + row + " should be null");
              } else {
                assertEquals(note, utf8(out, 3, row), label);
              }
            }
          }
          assertEquals(-1, scan.next(out), label + " served more than one batch");
          compared++;
        }
      }
    }
    return compared;
  }

  private static String utf8(DataChunk chunk, int slot, int row) {
    return new String(
        chunk.vector(slot).utf8Bytes(row).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
        java.nio.charset.StandardCharsets.UTF_8);
  }

  @Test
  @SuppressWarnings("unchecked")
  void timestampPropertyDecodesToTheNativeCapture() {
    Map<String, Object> capture = null;
    for (Map<String, Object> candidate :
        (List<Map<String, Object>>) databaseFacts("csr-scan-db").get("captures")) {
      if ("knows-timestamp-list-1".equals(candidate.get("label"))) {
        capture = candidate;
      }
    }
    assertNotNull(capture);
    List<Object> rows =
        (List<Object>)
            ((Map<String, Object>)
                    NodeScanFixtures.MiniJson.parse(
                        CsrFixtures.root().resolve((String) capture.get("expectedRowsFile"))))
                .get("rows");
    assertEquals(1, rows.size());
    List<Object> captured = (List<Object>) rows.getFirst();
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      assertEquals("ts", table.columnName(4));
      List<Integer> projection = List.of(0, 1, 4);
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, projection, governor, scope)) {
        DataChunk out = outputFor(table, projection);
        scan.init(boundVector(table.srcTableId(), Long.parseLong((String) captured.get(0))));
        assertEquals(1, scan.next(out));
        assertEquals(
            Long.parseLong(((String) captured.get(1)).split(":")[1]),
            out.vector(1).getId(0).offset());
        // Native renders a TIMESTAMP as its microseconds since the epoch in UTC.
        java.time.Instant instant =
            java.time.LocalDateTime.parse(((String) captured.get(2)).replace(' ', 'T'))
                .toInstant(java.time.ZoneOffset.UTC);
        long micros =
            Math.addExact(
                Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1000);
        assertFalse(out.vector(2).isNull(0));
        assertEquals(micros, out.vector(2).getLong(0));
        assertEquals(-1, scan.next(out));
      }
    }
  }

  @Test
  void neighborMaskDropsChildrenAndRebuildsPrefixes() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      SemiMask mask = TestSemiMasks.create(4000);
      mask.mask(10);
      mask.enable();
      try (RelTableScanState scan =
          table.scan(
              TestReads.snapshot(table),
              RelDirection.BWD,
              List.of(0, 1, 2),
              mask,
              null,
              governor,
              scope)) {
        DataChunk out = outputFor(table, List.of(0, 1, 2));
        scan.init(boundVector(0, 9));
        int count = scan.next(out);
        assertEquals(2048, count);
        assertEquals(2048, scan.prefixOffsets()[1]);
        assertEquals(
            2048,
            table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 9, mask));
        assertTrue(scan.metrics().rowsDroppedByNeighborMask() > 0);
        assertEquals(
            0,
            table.degree(
                TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 9, emptyMask()));
      }
    }
  }

  @Test
  void emptyEnabledMaskSkipsTheBatchBeforeDecoding() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(
              TestReads.snapshot(table),
              RelDirection.BWD,
              List.of(0, 1, 2),
              emptyMask(),
              null,
              governor,
              scope)) {
        DataChunk out = outputFor(table, List.of(0, 1, 2));
        out.reset(1);
        out.vector(0).setId(0, new InternalId(0, 123));
        scan.init(boundVector(0, 9));
        assertEquals(-1, scan.next(out));
        assertEquals(0, out.rowCount());
        assertEquals(null, out.state().packedSlices());
        assertEquals(0, scan.metrics().pagesRead());
        assertEquals(1, scan.metrics().pagesSkipped(ScanMetrics.SkipReason.SEMI_MASK_EMPTY));
      }
    }
  }

  private static SemiMask emptyMask() {
    SemiMask mask = TestSemiMasks.create(4000);
    mask.enable();
    return mask;
  }

  @Test
  void allSelectionHonorsNonZeroStart() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkrel")) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(
              TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1, 2), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1, 2));
        DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        boundChunks.add(chunk);
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), chunk.capacity(), chunk.state(), governor, scope);
        chunk.setVector(0, ids);
        chunk.reset(4);
        ids.setId(2, new InternalId(2, 0));
        ids.setId(3, new InternalId(2, 1023));
        chunk.setSelection(SelectionVector.all(2, 2));
        scan.init(ids);
        assertEquals(2, scan.next(out));
        assertArrayEquals(new int[] {2, 3}, scan.servedParentPositions());
        assertArrayEquals(new long[] {0, 1, 2}, scan.prefixOffsets());
      }
    }
  }

  @Test
  void projectionOrderDoesNotChangeMaskedNeighborDecode() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      SemiMask mask = TestSemiMasks.create(4000);
      mask.mask(10);
      mask.enable();
      List<Integer> projection = List.of(1, 0, 2);
      try (RelTableScanState scan =
          table.scan(
              TestReads.snapshot(table),
              RelDirection.BWD,
              projection,
              mask,
              null,
              governor,
              scope)) {
        DataChunk out = outputFor(table, projection);
        scan.init(boundVector(0, 9));
        int count = scan.next(out);
        assertEquals(2048, count);
        assertEquals(2048, scan.prefixOffsets()[1]);
        assertEquals(10, out.vector(1).getId(0).offset());
        assertEquals(0, out.vector(1).getId(0).tableId());
      }
    }
  }

  @Test
  void outOfRangeBoundOffsetIsRejectedBeforeExpansion() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1));
        FormatException failure =
            assertThrows(FormatException.class, () -> scan.init(boundVector(0, 5000)));
        assertTrue(failure.getMessage().contains("5000"));
        assertEquals(0, scan.frames().outstandingPins());
      }
      assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
    }
  }

  @Test
  void boundNodeFromAnotherTableIsRejectedBeforeExpansion() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
        FormatException failure =
            assertThrows(FormatException.class, () -> scan.init(boundVector(999, 0)));
        assertTrue(failure.getMessage().contains("not in the bound table"));
        assertEquals(0, scan.frames().outstandingPins());
      }
      assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
    }
  }

  @Test
  void maskedRangeCountMatchesDegreeAcrossGroups() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "bulkrel")) {
      RelTable table = opened.table();
      assertEquals(
          5,
          table.count(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0, 131080));
    }
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      SemiMask mask = TestSemiMasks.create(4000);
      mask.mask(10);
      mask.enable();
      assertEquals(
          table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 9, mask),
          table.count(
              TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 9, 10, mask));
    }
  }

  @Test
  void interruptedScanPublishesNoBatch() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
        DataChunk out = outputFor(table, List.of(0, 1));
        scan.init(boundVector(0, 8));
        Thread.currentThread().interrupt();
        try {
          IllegalStateException failure =
              assertThrows(IllegalStateException.class, () -> scan.next(out));
          assertTrue(failure.getMessage().contains("interrupted"));
        } finally {
          Thread.interrupted();
        }
        assertEquals(0, out.rowCount());
        assertEquals(null, out.state().packedSlices());
      }
    }
  }

  @Test
  void repeatedIdenticalReadsReportIdenticalAccounting() {
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      RelTable table = opened.table();
      ScanMetrics.Snapshot first = runAccounting(table);
      ScanMetrics.Snapshot second = runAccounting(table);
      assertEquals(first, second);
      assertEquals(2047, first.childrenEmitted());
      assertEquals(1, first.parentsServed());
      assertEquals(1, first.morselsEmitted());
      assertTrue(first.pagesRead() > 0);
      assertTrue(first.valuesDecoded() > 0);
      assertEquals(0, first.rowsDroppedByNeighborMask());
    }
  }

  private ScanMetrics.Snapshot runAccounting(RelTable table) {
    TestPageCaches.coldStart(table.cache());
    try (RelTableScanState scan =
        table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
      DataChunk out = outputFor(table, List.of(0, 1));
      scan.init(boundVector(0, 8));
      while (scan.next(out) >= 0) {
        // Drain the list; counters are read after the final batch.
      }
      return scan.metrics().snapshot();
    }
  }

  @Test
  void csrcReadsLeaveTheDatabaseFileUnchanged() {
    String before = CsrFixtures.sha256(CsrFixtures.db("csr-scan-db"));
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows")) {
      opened
          .table()
          .degree(TestReads.snapshot(opened.table()), TestReads.GOVERNOR, RelDirection.FWD, 8);
      assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
    }
    assertEquals(before, CsrFixtures.sha256(CsrFixtures.db("csr-scan-db")));
  }
}
