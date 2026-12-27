package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Steady-state batches of in-memory node scans and extends allocate a per-batch constant and
 * nothing per row or edge, so operator allocation tests over in-memory sources measure the
 * operator. The budget is the native scan state's per-batch allowance.
 */
class InMemoryAllocationBudgetTest {

  /** Write views and shells of one batch may differ by a few bytes between table sizes. */
  private static final long ROW_COUNT_TOLERANCE_BYTES = 64;

  private static InMemoryTables tables(int nodes, int edgesPerNode) {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "N",
                "id",
                property("id", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING),
                property("b", LogicalTypeId.BOOL))
            .rel("E", "N", "N", property("w", LogicalTypeId.INT64));
    Object[] ids = new Object[nodes];
    Object[] strings = new Object[nodes];
    Object[] bools = new Object[nodes];
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
      strings[i] = i % 7 == 0 ? null : "value-" + i;
      bools[i] = i % 3 == 0;
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(schema)
            .column("N", "id", ids)
            .column("N", "s", strings)
            .column("N", "b", bools);
    for (int node = 0; node < nodes; node++) {
      for (int k = 0; k < edgesPerNode; k++) {
        builder.edge("E", node, (node + k + 1) % nodes, (long) k);
      }
    }
    return builder.build();
  }

  /** One node-scan batch per call; the range reopens when drained. */
  private static final class NodeBatch implements Runnable {
    private final NodeTableScan scan;
    private final DataChunk chunk;
    private final long end;
    long rows;

    NodeBatch(NodeTableScan scan, DataChunk chunk, long end) {
      this.scan = scan;
      this.chunk = chunk;
      this.end = end;
    }

    @Override
    public void run() {
      if (!scan.next(chunk)) {
        scan.openRange(0, end);
        scan.next(chunk);
      }
      rows += chunk.rowCount();
    }
  }

  /** One extend batch per call; the bound batch is captured again when exhausted. */
  private static final class ExtendBatch implements Runnable {
    private final RelTableScan scan;
    private final DataChunk bound;
    private final DataChunk out;
    long children;

    ExtendBatch(RelTableScan scan, DataChunk bound, DataChunk out) {
      this.scan = scan;
      this.bound = bound;
      this.out = out;
    }

    @Override
    public void run() {
      int emitted = scan.next(out);
      if (emitted < 0) {
        scan.init(bound.vector(0));
        emitted = scan.next(out);
      }
      children += emitted;
    }
  }

  private static long nodeBatchBytes(InMemoryTables tables, long[] rows) {
    NodeTableSource table = tables.nodeTable("N");
    List<Integer> projection = List.of(NodeTableSource.INTERNAL_ID_COLUMN_ID, 0, 1, 2);
    try (NodeTableScan scan =
            table.scan(
                InMemoryReads.snapshot(),
                projection,
                Map.of(),
                null,
                null,
                new GovernedMemory(InMemoryReads.GOVERNOR, InMemoryReads.SCOPE));
        DataChunk chunk = InMemoryReads.chunk(scan.vectorLayouts())) {
      NodeBatch batch = new NodeBatch(scan, chunk, table.cardinality());
      long bytes = AllocationBudget.bytesPerIteration(batch);
      rows[0] = batch.rows;
      return bytes;
    }
  }

  private static long extendBatchBytes(InMemoryTables tables, long[] children) {
    RelTableSource table = tables.relTable("E");
    long[] offsets = new long[(int) Math.min(2048, tables.nodeTable("N").cardinality())];
    for (int i = 0; i < offsets.length; i++) {
      offsets[i] = i;
    }
    try (RelTableScan scan =
            table.scan(
                InMemoryReads.snapshot(),
                RelDirection.FWD,
                List.of(0, 1, 2),
                null,
                null,
                InMemoryReads.MEMORY);
        DataChunk bound = InMemoryReads.bound(0, offsets);
        DataChunk out = InMemoryReads.chunk(scan.vectorLayouts())) {
      scan.init(bound.vector(0));
      ExtendBatch batch = new ExtendBatch(scan, bound, out);
      long bytes = AllocationBudget.bytesPerIteration(batch);
      children[0] = batch.children;
      return bytes;
    }
  }

  @Tag("allocation")
  @Test
  void nodeScanBatchesAllocateNoObjectPerRow() {
    long[] fewRows = new long[1];
    long[] manyRows = new long[1];
    long few = nodeBatchBytes(tables(16, 0), fewRows);
    long many = nodeBatchBytes(tables(8192, 0), manyRows);
    AllocationBudget.assertRowCountIndependent(
        "in-memory node scan", few, many, ROW_COUNT_TOLERANCE_BYTES);
    assertTrue(
        many <= NodeTableScanState.SCAN_STATE_BUDGET_BYTES,
        "in-memory node scan allocated " + many + " heap bytes per batch");
    assertTrue(manyRows[0] > fewRows[0] * 100, "the large scan emits full batches");
  }

  @Tag("allocation")
  @Test
  void extendBatchesAllocateNoObjectPerEdge() {
    long[] fewChildren = new long[1];
    long[] manyChildren = new long[1];
    long few = extendBatchBytes(tables(16, 1), fewChildren);
    long many = extendBatchBytes(tables(2048, 4), manyChildren);
    AllocationBudget.assertRowCountIndependent(
        "in-memory extend", few, many, ROW_COUNT_TOLERANCE_BYTES);
    assertTrue(
        many <= NodeTableScanState.SCAN_STATE_BUDGET_BYTES,
        "in-memory extend allocated " + many + " heap bytes per batch");
    assertTrue(manyChildren[0] > fewChildren[0] * 100, "the large extend emits full batches");
  }
}
