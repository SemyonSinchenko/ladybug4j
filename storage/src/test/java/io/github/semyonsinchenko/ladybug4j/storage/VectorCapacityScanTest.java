package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The batch window of the storage scans is the output chunk's capacity, the execution vector
 * capacity, and independent of the format windows: node-scan ranges stay aligned to the
 * chunked-node-group capacity and CSR headers decode in fixed windows. Scans of the mid-scale
 * fixture at 1 024, 2 048, 4 096 and 16 384 rows return the same rows, every batch fills its window
 * up to the capacity, and none exceeds it.
 */
class VectorCapacityScanTest {

  private static final int[] CAPACITIES = {1024, Limits.DEFAULT_VECTOR_CAPACITY, 4096, 16384};

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("vector-capacity-scan", ScopeRole.QUERY);
    governor = new MemoryGovernor(512L << 20, new MemoryMetrics());
  }

  @AfterEach
  void close() {
    scope.close();
  }

  /** The rows, a checksum of every value with its offset, the batches, and the largest batch. */
  private record Scanned(long rows, long checksum, long batches, long maxBatch) {}

  private Scanned scanNodes(
      MidScaleFixtures.Opened opened, NodeTable table, int capacity, long start, long end) {
    List<Integer> projection = new ArrayList<>();
    projection.add(NodeTable.INTERNAL_ID_COLUMN_ID);
    for (int columnId = 0; columnId < table.columnCount(); columnId++) {
      projection.add(columnId);
    }
    long rows = 0;
    long checksum = 0;
    long batches = 0;
    long maxBatch = 0;
    try (NodeTableScanState scan =
            table.scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
        DataChunk chunk = DataChunk.create(capacity, governor, scope)) {
      for (int slot = 0; slot < projection.size(); slot++) {
        chunk.setVector(
            slot,
            ValueVector.allocate(
                scan.vectorLayouts().get(slot), capacity, chunk.state(), governor, scope));
      }
      if (start >= 0) {
        scan.openRange(start, end);
      }
      while (scan.next(chunk)) {
        int count = chunk.rowCount();
        batches++;
        maxBatch = Math.max(maxBatch, count);
        VectorView ids = chunk.vector(0).view();
        for (int slot = 1; slot < projection.size(); slot++) {
          VectorView view = chunk.vector(slot).view();
          VectorLayout layout = scan.vectorLayouts().get(slot);
          for (int row = 0; row < count; row++) {
            long value;
            if (!view.isValid(row)) {
              value = -1;
            } else if (layout.form() == VectorLayout.Form.UTF8) {
              value =
                  MidScaleFixtures.fnv1a(
                      view.data(), view.utf8Start(row), view.utf8End(row) - view.utf8Start(row));
            } else if (layout.byteWidth() == 8) {
              value = view.getLong(row);
            } else if (layout.byteWidth() == 4) {
              value = view.getInt(row);
            } else {
              value = layout.byteWidth();
            }
            checksum += MidScaleFixtures.mix(value * 31 + slot, ids.offsetAt(row));
          }
        }
        rows += count;
      }
    }
    return new Scanned(rows, checksum, batches, maxBatch);
  }

  @Test
  void nodeScansAtEveryCapacityReturnTheSameRowsInBatchesOfTheCapacity() {
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open()) {
      NodeTable table = opened.nodeTable("Person");
      assertTrue(table.cardinality() > 16384, "the table spans several large batches");
      Scanned reference = scanNodes(opened, table, Limits.DEFAULT_VECTOR_CAPACITY, -1, -1);
      assertEquals(table.cardinality(), reference.rows());
      for (int capacity : CAPACITIES) {
        Scanned scanned = scanNodes(opened, table, capacity, -1, -1);
        String where = "capacity " + capacity;
        assertEquals(reference.rows(), scanned.rows(), where);
        assertEquals(reference.checksum(), scanned.checksum(), where);
        assertEquals(capacity, scanned.maxBatch(), where);
        // Batches never cross a node group, and every other batch is full.
        long groups = table.nodeGroups().numGroups();
        assertTrue(scanned.batches() <= (scanned.rows() + capacity - 1) / capacity + groups, where);
      }
    }
  }

  @Test
  void aRangeAlignedToTheChunkedGroupCapacityScansTheSameRowsAtEveryCapacity() {
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open()) {
      NodeTable table = opened.nodeTable("Person");
      long groupRows = table.numRowsInNodeGroup(0);
      // A range that starts on a format window but not on a 4 096 or 16 384 row boundary.
      long start = 3L * NativeFormat.CHUNKED_NODE_GROUP_CAPACITY;
      long end = Math.min(groupRows, start + 10L * NativeFormat.CHUNKED_NODE_GROUP_CAPACITY);
      Scanned reference = scanNodes(opened, table, Limits.DEFAULT_VECTOR_CAPACITY, start, end);
      assertEquals(end - start, reference.rows());
      for (int capacity : CAPACITIES) {
        Scanned scanned = scanNodes(opened, table, capacity, start, end);
        String where = "capacity " + capacity;
        assertEquals(reference.rows(), scanned.rows(), where);
        assertEquals(reference.checksum(), scanned.checksum(), where);
        assertEquals((end - start + capacity - 1) / capacity, scanned.batches(), where);
      }
    }
  }

  private Scanned expand(
      MidScaleFixtures.Opened opened,
      RelTable table,
      RelDirection direction,
      long[] nodes,
      int capacity) {
    long boundTableId = direction == RelDirection.FWD ? table.srcTableId() : table.dstTableId();
    List<Integer> projection = new ArrayList<>();
    for (int columnId = 0; columnId < table.columnCount(); columnId++) {
      projection.add(columnId);
    }
    long children = 0;
    long checksum = 0;
    long batches = 0;
    long maxBatch = 0;
    try (RelTableScanState scan =
            table.scan(
                opened.file().acquireReadSnapshot(), direction, projection, governor, scope);
        DataChunk bound = DataChunk.create(capacity, governor, scope);
        DataChunk out = DataChunk.create(capacity, governor, scope)) {
      ValueVector ids =
          ValueVector.allocate(VectorLayout.internalId(), capacity, bound.state(), governor, scope);
      bound.setVector(0, ids);
      for (int slot = 0; slot < projection.size(); slot++) {
        out.setVector(
            slot,
            ValueVector.allocate(
                scan.vectorLayouts().get(slot), capacity, out.state(), governor, scope));
      }
      for (int from = 0; from < nodes.length; from += capacity) {
        int count = Math.min(capacity, nodes.length - from);
        bound.reset(count);
        for (int i = 0; i < count; i++) {
          ids.setId(i, new InternalId(boundTableId, nodes[from + i]));
        }
        scan.init(ids);
        int produced;
        while ((produced = scan.next(out)) >= 0) {
          batches++;
          maxBatch = Math.max(maxBatch, produced);
          int[] parents = scan.servedParentPositions();
          long[] prefix = scan.prefixOffsets();
          VectorView neighbors = out.vector(0).view();
          for (int p = 0; p < parents.length; p++) {
            long boundOffset = nodes[from + parents[p]];
            for (long child = prefix[p]; child < prefix[p + 1]; child++) {
              checksum += MidScaleFixtures.mix(neighbors.offsetAt((int) child), boundOffset);
            }
          }
          children += produced;
        }
      }
    }
    return new Scanned(children, checksum, batches, maxBatch);
  }

  @Test
  void extendsAtEveryCapacityReturnTheSameChildrenInBatchesOfTheCapacity() {
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open()) {
      RelTable knows = opened.relTable("KNOWS");
      NodeTable person = opened.nodeTable("Person");
      // Every third node, so bound batches span several CSR header decode windows.
      long[] nodes = new long[(int) Math.min(40_000, person.cardinality() / 3)];
      for (int i = 0; i < nodes.length; i++) {
        nodes[i] = 3L * i;
      }
      for (RelDirection direction : new RelDirection[] {RelDirection.FWD, RelDirection.BWD}) {
        Scanned reference = expand(opened, knows, direction, nodes, Limits.DEFAULT_VECTOR_CAPACITY);
        assertTrue(reference.rows() > 16384, "enough children for several large batches");
        for (int capacity : CAPACITIES) {
          Scanned scanned = expand(opened, knows, direction, nodes, capacity);
          String where = direction.lowerName() + " capacity " + capacity;
          assertEquals(reference.rows(), scanned.rows(), where);
          assertEquals(reference.checksum(), scanned.checksum(), where);
          assertTrue(scanned.maxBatch() <= capacity, where);
          assertTrue(scanned.maxBatch() > capacity / 2, where + ": " + scanned.maxBatch());
        }
      }
    }
  }
}
