package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkPool;
import io.github.semyonsinchenko.ladybug4j.common.vector.PooledBatch;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Steady-state allocation budgets of the storage read paths: a warm node scan over pooled chunks
 * and a warm CSR expansion allocate per batch at most the per-borrow shell constant plus the
 * documented scan-state allowance, independent of the batch row count, with no native allocation or
 * arena creation per batch; a repeated range count allocates nothing per call. Over a managed
 * budget, warm batches over resident pages make no budget reservation or release.
 */
class ScanAllocationBudgetTest {

  /**
   * Row-count independence tolerance: the small and full batches run different code paths (bound
   * re-initialization, run grouping), whose escape-analysis outcome can differ by a few shells
   * under parallel test load; a single object per row would cost at least 32 KiB per full batch.
   */
  private static final long ROW_COUNT_TOLERANCE_BYTES = 256;

  /** A pool retention ceiling above one full batch of the multi-segment fixture's strings. */
  private static final long RETAINED_SLOT_BYTES = 1L << 20;

  /** A scan table of {@code rows} rows: bit-packed INT64, nullable DATE, and dictionary STRING. */
  private static SyntheticScanTable.Opened table(Path dir, String name, int rows)
      throws java.io.IOException {
    java.nio.file.Files.createDirectories(dir);
    long[] ints = new long[rows];
    long[] dates = new long[rows];
    boolean[] dateNulls = new boolean[rows];
    long[] strings = new long[rows];
    for (int i = 0; i < rows; i++) {
      ints[i] = 1_000 + i * 7L;
      dates[i] = 18_000 + i % 400;
      dateNulls[i] = i % 5 == 0;
      strings[i] = SyntheticScanTable.encodeString("v" + (i % 37));
    }
    return SyntheticScanTable.named(name)
        .column(
            "i",
            SyntheticScanTable.INT64_TYPE,
            ints,
            null,
            SyntheticScanTable.SegmentCodec.BITPACKED)
        .column(
            "d",
            SyntheticScanTable.DATE_TYPE,
            dates,
            dateNulls,
            SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
        .column(
            "s",
            SyntheticScanTable.STRING_TYPE,
            strings,
            null,
            SyntheticScanTable.SegmentCodec.DICTIONARY)
        .build(dir);
  }

  /** One node-scan batch per call over a pooled chunk; rewinds the scan at the end of a pass. */
  private static final class NodeBatch implements Runnable {
    private final NodeTableScanState scan;
    private final DataChunkPool pool;
    private long rows;

    NodeBatch(NodeTableScanState scan, DataChunkPool pool) {
      this.scan = scan;
      this.pool = pool;
    }

    @Override
    public void run() {
      PooledBatch batch = pool.acquire();
      DataChunk chunk = batch.chunk();
      if (!scan.next(chunk)) {
        scan.restart();
        scan.next(chunk);
      }
      rows += chunk.rowCount();
      batch.close();
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void nodeScanBatchesStayWithinTheBudget(@TempDir Path dir) throws Exception {
    SyntheticScanTable.Opened small = table(dir.resolve("small"), "small", 16);
    SyntheticScanTable.Opened large =
        table(dir.resolve("large"), "large", 2 * Limits.DEFAULT_VECTOR_CAPACITY);
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (small;
        large;
        PageFile smallFile = small.file();
        PageFile largeFile = large.file()) {
      for (List<Integer> projection :
          List.of(List.of(0), List.of(1), List.of(2), List.of(-1, 0, 1, 2))) {
        runNodeBudget(small, large, smallFile, largeFile, projection, null, governor, metrics);
      }
      // A semi mask keeps every third row; intersecting it allocates nothing per row or batch.
      runNodeBudget(small, large, smallFile, largeFile, List.of(-1, 0, 1, 2), 3, governor, metrics);
      // Absent slots write null rows of the installed vectors, beside
      // stored columns and alone, without a page read.
      int absent = NodeTableSource.ABSENT_COLUMN_ID;
      for (List<Integer> projection :
          List.of(List.of(-1, absent, 0, absent, 2), List.of(-1, absent, absent))) {
        runNodeBudget(small, large, smallFile, largeFile, projection, null, governor, metrics);
      }
    }
  }

  /**
   * A node scan whose row filter reads the bit-packed slot and keeps every third row compacts that
   * slot to the survivors and decodes the other slots at them through dense spans, with no native
   * allocation and no heap array per batch.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void filteredNodeScanBatchesStayWithinTheBudget(@TempDir Path dir) throws Exception {
    SyntheticScanTable.Opened small = table(dir.resolve("small"), "small", 16);
    SyntheticScanTable.Opened large =
        table(dir.resolve("large"), "large", 2 * Limits.DEFAULT_VECTOR_CAPACITY);
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (small;
        large;
        PageFile smallFile = small.file();
        PageFile largeFile = large.file()) {
      runNodeBudget(
          small,
          large,
          smallFile,
          largeFile,
          List.of(-1, 0, 1, 2),
          null,
          new KeepEveryNth(3, 1),
          governor,
          metrics);
    }
  }

  /** Keeps every {@code stride}th row of each batch, reading slot {@code slot} in its one stage. */
  private record KeepEveryNth(int stride, int slot) implements ScanRowFilter {

    @Override
    public boolean active() {
      return true;
    }

    @Override
    public int stages() {
      return 1;
    }

    @Override
    public boolean reads(int stage, int slot) {
      return slot == this.slot;
    }

    @Override
    public boolean reads(int slot) {
      return slot == this.slot;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      int passing = 0;
      for (int row = 0; row < count; row += stride) {
        kept[passing++] = row;
      }
      return passing;
    }
  }

  /**
   * {@code layouts} with each absent slot's {@code null} entry replaced by the layout its caller
   * installs: nullable STRING and INT64 in turn.
   */
  private static List<VectorLayout> installAbsent(List<VectorLayout> layouts) {
    List<VectorLayout> installed = new ArrayList<>(layouts);
    int absent = 0;
    for (int slot = 0; slot < installed.size(); slot++) {
      if (installed.get(slot) == null) {
        installed.set(
            slot, absent++ % 2 == 0 ? VectorLayout.utf8(true) : VectorLayout.fixedWidth(8, true));
      }
    }
    return installed;
  }

  private static void runNodeBudget(
      SyntheticScanTable.Opened small,
      SyntheticScanTable.Opened large,
      PageFile smallFile,
      PageFile largeFile,
      List<Integer> projection,
      Integer maskStride,
      MemoryGovernor governor,
      MemoryMetrics metrics) {
    runNodeBudget(
        small, large, smallFile, largeFile, projection, maskStride, null, governor, metrics);
  }

  private static void runNodeBudget(
      SyntheticScanTable.Opened small,
      SyntheticScanTable.Opened large,
      PageFile smallFile,
      PageFile largeFile,
      List<Integer> projection,
      Integer maskStride,
      ScanRowFilter rowFilter,
      MemoryGovernor governor,
      MemoryMetrics metrics) {
    try (MemoryScope scope = MemoryScope.create("node-budget", ScopeRole.WORKER);
        NodeTableScanState smallScan =
            small
                .table()
                .scan(
                    smallFile.acquireReadSnapshot(),
                    projection,
                    java.util.Map.of(),
                    mask(16, maskStride),
                    rowFilter,
                    governor,
                    scope);
        NodeTableScanState largeScan =
            large
                .table()
                .scan(
                    largeFile.acquireReadSnapshot(),
                    projection,
                    java.util.Map.of(),
                    mask(2 * Limits.DEFAULT_VECTOR_CAPACITY, maskStride),
                    rowFilter,
                    governor,
                    scope);
        DataChunkPool smallPool =
            DataChunkPool.create("small", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        DataChunkPool largePool =
            DataChunkPool.create("large", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      smallPool.defineShape(installAbsent(smallScan.vectorLayouts()));
      largePool.defineShape(installAbsent(largeScan.vectorLayouts()));
      NodeBatch few = new NodeBatch(smallScan, smallPool);
      NodeBatch many = new NodeBatch(largeScan, largePool);
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        few.run();
        many.run();
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long fewBytes = AllocationBudget.bytesPerIteration(few);
      long manyBytes = AllocationBudget.bytesPerIteration(many);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      String what =
          "node scan "
              + projection
              + (maskStride == null ? "" : " masked")
              + (rowFilter == null ? "" : " filtered");
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), what + " native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), what + " arena creation");
      AllocationBudget.assertRowCountIndependent(
          what, fewBytes, manyBytes, ROW_COUNT_TOLERANCE_BYTES);
      long budget =
          DataChunkPool.borrowShellBudgetBytes(projection.size())
              + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
      assertTrue(
          manyBytes <= budget,
          what + " allocated " + manyBytes + " heap bytes per batch; budget " + budget);
      assertTrue(many.rows > few.rows);
    }
  }

  /** One node-scan batch per call that reopens a fixed range whenever the range is drained. */
  private static final class RangeBatch implements Runnable {
    private final NodeTableScanState scan;
    private final DataChunkPool pool;
    private final long start;
    private final long end;
    private final int slice;
    private final int sliceCount;
    private long rows;

    RangeBatch(NodeTableScanState scan, DataChunkPool pool, long start, long end) {
      this(scan, pool, start, end, 0, 1);
    }

    RangeBatch(
        NodeTableScanState scan,
        DataChunkPool pool,
        long start,
        long end,
        int slice,
        int sliceCount) {
      this.scan = scan;
      this.pool = pool;
      this.start = start;
      this.end = end;
      this.slice = slice;
      this.sliceCount = sliceCount;
      scan.openRange(start, end, slice, sliceCount);
    }

    @Override
    public void run() {
      PooledBatch batch = pool.acquire();
      DataChunk chunk = batch.chunk();
      if (!scan.next(chunk)) {
        scan.openRange(start, end, slice, sliceCount);
        scan.next(chunk);
      }
      rows += chunk.rowCount();
      batch.close();
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void reopenedNodeRangesStayWithinTheBudget(@TempDir Path dir) throws Exception {
    int vector = Limits.DEFAULT_VECTOR_CAPACITY;
    SyntheticScanTable.Opened large = table(dir.resolve("ranges"), "ranges", 3 * vector);
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    List<Integer> projection = List.of(-1, 0, 1, 2);
    try (PageFile file = large.file();
        MemoryScope scope = MemoryScope.create("range-budget", ScopeRole.WORKER);
        NodeTableScanState scan =
            large.table().scan(file.acquireReadSnapshot(), projection, governor, scope);
        DataChunkPool pool = DataChunkPool.create("ranges", 1, vector, governor, scope)) {
      pool.defineShape(scan.vectorLayouts());
      // One-batch ranges reopen on every other call: the reopen path is part of the steady state.
      RangeBatch reopening = new RangeBatch(scan, pool, vector, 2L * vector);
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        reopening.run();
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long bytes = AllocationBudget.bytesPerIteration(reopening);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(
          before.ownersAllocated(), after.ownersAllocated(), "range reopen native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "range reopen arena creation");
      long budget =
          DataChunkPool.borrowShellBudgetBytes(projection.size())
              + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
      assertTrue(
          bytes <= budget,
          "range reopen allocated " + bytes + " heap bytes per batch; budget " + budget);
      assertTrue(reopening.rows > 0);
    }
  }

  @Test
  @Timeout(300)
  void theRankSlicesOfATwoWindowRangePartitionItsRows(@TempDir Path dir) throws Exception {
    int vector = Limits.DEFAULT_VECTOR_CAPACITY;
    SyntheticScanTable.Opened large = table(dir.resolve("partition"), "partition", 3 * vector);
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (PageFile file = large.file();
        MemoryScope scope = MemoryScope.create("slice-partition", ScopeRole.WORKER);
        NodeTableScanState scan =
            large.table().scan(file.acquireReadSnapshot(), List.of(-1, 0), governor, scope);
        DataChunkPool pool = DataChunkPool.create("partition", 1, vector, governor, scope)) {
      pool.defineShape(scan.vectorLayouts());
      List<Long> whole = rangeOffsets(scan, pool, vector, 3L * vector, 0, 1);
      assertEquals(2 * vector, whole.size());
      for (int slices : new int[] {2, 3, 7}) {
        List<Long> joined = new ArrayList<>();
        for (int slice = 0; slice < slices; slice++) {
          joined.addAll(rangeOffsets(scan, pool, vector, 3L * vector, slice, slices));
        }
        // Every window is sliced on its own, so the slices hold every row once, not in order.
        joined.sort(null);
        assertEquals(whole, joined, slices + " slices");
      }
      assertThrows(IllegalArgumentException.class, () -> scan.openRange(0, vector, 3, 3));
      assertThrows(IllegalArgumentException.class, () -> scan.openRange(0, vector, 0, 0));
    }
  }

  private static List<Long> rangeOffsets(
      NodeTableScanState scan, DataChunkPool pool, long start, long end, int slice, int slices) {
    List<Long> offsets = new ArrayList<>();
    scan.openRange(start, end, slice, slices);
    while (true) {
      try (PooledBatch batch = pool.acquire()) {
        DataChunk chunk = batch.chunk();
        if (!scan.next(chunk)) {
          return offsets;
        }
        for (int row = 0; row < chunk.rowCount(); row++) {
          offsets.add(chunk.vector(0).offsetAt(row));
        }
      }
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void reopenedRankSlicesStayWithinTheBudget(@TempDir Path dir) throws Exception {
    int vector = Limits.DEFAULT_VECTOR_CAPACITY;
    SyntheticScanTable.Opened large = table(dir.resolve("slices"), "slices", 3 * vector);
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    List<Integer> projection = List.of(-1, 0, 1, 2);
    try (PageFile file = large.file();
        MemoryScope scope = MemoryScope.create("slice-budget", ScopeRole.WORKER);
        NodeTableScanState scan =
            large.table().scan(file.acquireReadSnapshot(), projection, governor, scope);
        DataChunkPool pool = DataChunkPool.create("slices", 1, vector, governor, scope)) {
      pool.defineShape(scan.vectorLayouts());
      // Slice 1 of 3 of a one-window range: the slice's rows are moved to the front of the
      // window's reused position scratch, and only they are decoded.
      RangeBatch sliced = new RangeBatch(scan, pool, vector, 2L * vector, 1, 3);
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        sliced.run();
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long bytes = AllocationBudget.bytesPerIteration(sliced);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), "slice native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "slice arena creation");
      long budget =
          DataChunkPool.borrowShellBudgetBytes(projection.size())
              + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
      assertTrue(
          bytes <= budget,
          "rank slice allocated " + bytes + " heap bytes per batch; budget " + budget);
      assertTrue(sliced.rows > 0);
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void multiSegmentStringBatchesStayWithinTheBudget() {
    // Every steady-state batch is the morsel that crosses a native string segment boundary, so
    // it resolves two segment runs through two dictionaries.
    int vector = Limits.DEFAULT_VECTOR_CAPACITY;
    long boundary = NodeScanMultiSegmentStringTest.segmentStarts().get(1);
    long start = boundary / vector * vector;
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    for (List<Integer> projection : List.of(List.of(1), List.of(-1, 0, 1))) {
      try (NodeScanFixtures.Opened opened =
              NodeScanFixtures.open(
                  NodeScanMultiSegmentStringTest.DATABASE, NodeScanMultiSegmentStringTest.TABLE);
          MemoryScope scope = MemoryScope.create("multi-segment-budget", ScopeRole.WORKER);
          NodeTableScanState scan =
              opened
                  .table()
                  .scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
          // The default retention ceiling counts one byte per string row, so a slot holding a
          // full batch of these 7-byte values would be discarded and rebuilt on every return; the
          // pinned ceiling keeps the slot, so the measurement covers the scan alone.
          DataChunkPool pool =
              DataChunkPool.create(
                  "multi-segment", 1, vector, governor, scope, RETAINED_SLOT_BYTES)) {
        pool.defineShape(scan.vectorLayouts());
        RangeBatch crossing = new RangeBatch(scan, pool, start, start + vector);
        for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
          crossing.run();
        }
        MemoryMetrics.Snapshot before = metrics.snapshot();
        long bytes = AllocationBudget.bytesPerIteration(crossing);
        MemoryMetrics.Snapshot after = metrics.snapshot();
        String what = "multi-segment string batch " + projection;
        assertEquals(
            before.ownersAllocated(), after.ownersAllocated(), what + " native allocation");
        assertEquals(before.arenasCreated(), after.arenasCreated(), what + " arena creation");
        long budget =
            DataChunkPool.borrowShellBudgetBytes(projection.size())
                + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
        assertTrue(
            bytes <= budget,
            what + " allocated " + bytes + " heap bytes per batch; budget " + budget);
        assertTrue(crossing.rows > 0);
      }
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void alpBatchesStayWithinTheBudget() {
    // floats-db F: ALP with a bit-packed child and exceptions on several pages (d_manyexc,
    // f_manyexc), with nulls (d_alp, f_alp), and with a constant child (f_constchild). Every
    // steady-state batch decodes a full vector and patches its exceptions.
    int vector = Limits.DEFAULT_VECTOR_CAPACITY;
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    List<Integer> projection = List.of(5, 7, 11, 12, 14);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("floats-db", "F");
        MemoryScope scope = MemoryScope.create("alp-budget", ScopeRole.WORKER);
        NodeTableScanState scan =
            opened.table().scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
        DataChunkPool pool = DataChunkPool.create("alp", 1, vector, governor, scope)) {
      pool.defineShape(scan.vectorLayouts());
      RangeBatch batch = new RangeBatch(scan, pool, 0, vector);
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        batch.run();
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long bytes = AllocationBudget.bytesPerIteration(batch);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), "ALP native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "ALP arena creation");
      long budget =
          DataChunkPool.borrowShellBudgetBytes(projection.size())
              + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
      assertTrue(bytes <= budget, "ALP batch allocated " + bytes + " bytes; budget " + budget);
      assertTrue(batch.rows > 0);
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void wideBatchesStayWithinTheBudget() {
    // exact-db N: bit-packed INT128 at widths 9, 91 and 13 with a frame of reference (h_small,
    // h_wide, h_for), uncompressed INT128 and UINT128 (h_full, u_mix), a 16-byte constant
    // (h_const) and a bit-packed DECIMAL(38, 10) (d38_pack), all with nulls.
    int vector = Limits.DEFAULT_VECTOR_CAPACITY;
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    List<Integer> projection = List.of(1, 2, 3, 5, 6, 7, 15);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("exact-db", "N");
        MemoryScope scope = MemoryScope.create("wide-budget", ScopeRole.WORKER);
        NodeTableScanState scan =
            opened.table().scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
        // The default retention ceiling is below one batch of seven 16-byte columns; above it a
        // returned slot would be discarded and reallocated on every batch.
        DataChunkPool pool = DataChunkPool.create("wide", 1, vector, governor, scope, 1L << 20)) {
      pool.defineShape(scan.vectorLayouts());
      RangeBatch batch = new RangeBatch(scan, pool, 0, vector);
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        batch.run();
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long bytes = AllocationBudget.bytesPerIteration(batch);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), "wide native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "wide arena creation");
      long budget =
          DataChunkPool.borrowShellBudgetBytes(projection.size())
              + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
      assertTrue(bytes <= budget, "wide batch allocated " + bytes + " bytes; budget " + budget);
      assertTrue(batch.rows > 0);
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void timestampBatchesStayWithinTheBudget() {
    // temporal-db N: bit-packed TIMESTAMP_NS with a positive frame of reference and nulls
    // (ns_pos), bit-packed before the epoch (ns_neg), and a constant (ns_const); every batch
    // decodes the whole 2,000-row group.
    int vector = Limits.DEFAULT_VECTOR_CAPACITY;
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    List<Integer> projection = List.of(16, 17, 19);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("temporal-db", "N");
        MemoryScope scope = MemoryScope.create("timestamp-budget", ScopeRole.WORKER);
        NodeTableScanState scan =
            opened.table().scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
        DataChunkPool pool = DataChunkPool.create("timestamp", 1, vector, governor, scope)) {
      assertEquals("ns_pos", opened.table().columnName(16));
      assertEquals(LogicalTypeId.TIMESTAMP_NS, opened.table().columnType(16).type().id());
      pool.defineShape(scan.vectorLayouts());
      RangeBatch batch = new RangeBatch(scan, pool, 0, opened.table().cardinality());
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        batch.run();
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long bytes = AllocationBudget.bytesPerIteration(batch);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(
          before.ownersAllocated(), after.ownersAllocated(), "timestamp native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "timestamp arena creation");
      long budget =
          DataChunkPool.borrowShellBudgetBytes(projection.size())
              + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
      assertTrue(
          bytes <= budget, "timestamp batch allocated " + bytes + " bytes; budget " + budget);
      assertTrue(batch.rows > 0);
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void intervalBatchesStayWithinTheBudget() {
    // interval-db N: the uncompressed top-level INTERVAL column with nulls; every batch decodes
    // the whole 640-row group.
    int vector = Limits.DEFAULT_VECTOR_CAPACITY;
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    List<Integer> projection = List.of(1);
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("interval-db", "N");
        MemoryScope scope = MemoryScope.create("interval-budget", ScopeRole.WORKER);
        NodeTableScanState scan =
            opened.table().scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
        DataChunkPool pool = DataChunkPool.create("interval", 1, vector, governor, scope)) {
      assertEquals(LogicalTypeId.INTERVAL, opened.table().columnType(1).type().id());
      pool.defineShape(scan.vectorLayouts());
      RangeBatch batch = new RangeBatch(scan, pool, 0, opened.table().cardinality());
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        batch.run();
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long bytes = AllocationBudget.bytesPerIteration(batch);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), "interval native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "interval arena creation");
      long budget =
          DataChunkPool.borrowShellBudgetBytes(projection.size())
              + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
      assertTrue(bytes <= budget, "interval batch allocated " + bytes + " bytes; budget " + budget);
      assertTrue(batch.rows > 0);
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void sparseStringReferenceBatchesStayWithinTheBudget(@TempDir Path dir) throws Exception {
    // Every row holds its own dictionary entry, and the mask keeps every seventh row, so each
    // morsel references about 293 entries scattered over a 2,048-entry span: the sparse path.
    int rows = 2 * Limits.DEFAULT_VECTOR_CAPACITY;
    long[] strings = new long[rows];
    for (int i = 0; i < rows; i++) {
      strings[i] = SyntheticScanTable.encodeString(String.format("s%07d", i));
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("sparse")
            .column(
                "s",
                SyntheticScanTable.STRING_TYPE,
                strings,
                null,
                SyntheticScanTable.SegmentCodec.DICTIONARY)
            .build(dir);
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    List<Integer> projection = List.of(0);
    try (opened;
        PageFile file = opened.file();
        MemoryScope scope = MemoryScope.create("sparse-string-budget", ScopeRole.WORKER);
        NodeTableScanState scan =
            opened
                .table()
                .scan(
                    file.acquireReadSnapshot(),
                    projection,
                    java.util.Map.of(),
                    mask(rows, 7),
                    null,
                    governor,
                    scope);
        DataChunkPool pool =
            DataChunkPool.create("sparse", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      pool.defineShape(scan.vectorLayouts());
      NodeBatch sparse = new NodeBatch(scan, pool);
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        sparse.run();
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long bytes = AllocationBudget.bytesPerIteration(sparse);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(
          before.ownersAllocated(), after.ownersAllocated(), "sparse string native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "sparse string arena creation");
      long budget =
          DataChunkPool.borrowShellBudgetBytes(projection.size())
              + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
      assertTrue(
          bytes <= budget,
          "sparse string batch allocated " + bytes + " heap bytes per batch; budget " + budget);
      assertTrue(sparse.rows > 0);
    }
  }

  /** An enabled mask over {@code rows} offsets keeping every {@code stride}-th, or none. */
  private static SemiMask mask(int rows, Integer stride) {
    if (stride == null) {
      return null;
    }
    SemiMask mask = TestSemiMasks.create(rows - 1);
    for (int offset = 0; offset < rows; offset += stride) {
      mask.mask(offset);
    }
    mask.enable();
    return mask;
  }

  /** One expansion batch per call; re-initializes the bound batch once it is exhausted. */
  private static final class CsrBatch implements Runnable {
    private final RelTableScanState scan;
    private final ValueVector bound;
    private final DataChunkPool pool;
    private long children;

    CsrBatch(RelTableScanState scan, ValueVector bound, DataChunkPool pool) {
      this.scan = scan;
      this.bound = bound;
      this.pool = pool;
    }

    @Override
    public void run() {
      PooledBatch batch = pool.acquire();
      DataChunk chunk = batch.chunk();
      int produced = scan.next(chunk);
      if (produced < 0) {
        scan.init(bound);
        produced = scan.next(chunk);
      }
      children += produced;
      batch.close();
    }
  }

  private static ValueVector boundBatch(
      DataChunk chunk, long tableId, long[] nodes, MemoryGovernor governor, MemoryScope scope) {
    ValueVector ids =
        ValueVector.allocate(
            VectorLayout.internalId(), chunk.capacity(), chunk.state(), governor, scope);
    chunk.setVector(0, ids);
    chunk.reset(nodes.length);
    for (int i = 0; i < nodes.length; i++) {
      ids.setId(i, new InternalId(tableId, nodes[i]));
    }
    return ids;
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void csrExpansionBatchesAndCountsStayWithinTheBudget() {
    long[] hub = {7};
    long[] lowDegree = new long[Limits.DEFAULT_VECTOR_CAPACITY];
    for (int i = 0; i < lowDegree.length; i++) {
      lowDegree[i] = 20_000 + i;
    }
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open();
        MemoryScope scope = MemoryScope.create("csr-budget", ScopeRole.WORKER)) {
      RelTable knows = opened.relTable("KNOWS");
      List<Integer> projection = List.of(0, 1, 2);
      List<VectorLayout> layouts = new ArrayList<>();
      layouts.add(VectorLayout.internalId());
      layouts.add(VectorLayout.internalId());
      layouts.add(Column.layoutOf(knows.columnType(2), "KNOWS", 2, knows.columnName(2)));
      try (RelTableScanState hubScan =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  projection,
                  governor,
                  scope);
          RelTableScanState lowScan =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  projection,
                  governor,
                  scope);
          RelTableScanState small =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  projection,
                  governor,
                  scope);
          DataChunk hubBound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunk lowBound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunk smallBound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunkPool pool =
              DataChunkPool.create("csr", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        pool.defineShape(layouts);
        ValueVector hubIds = boundBatch(hubBound, knows.srcTableId(), hub, governor, scope);
        ValueVector lowIds = boundBatch(lowBound, knows.srcTableId(), lowDegree, governor, scope);
        ValueVector smallIds =
            boundBatch(smallBound, knows.srcTableId(), new long[] {3}, governor, scope);
        hubScan.init(hubIds);
        lowScan.init(lowIds);
        small.init(smallIds);
        CsrBatch hubBatch = new CsrBatch(hubScan, hubIds, pool);
        CsrBatch lowBatch = new CsrBatch(lowScan, lowIds, pool);
        CsrBatch smallBatch = new CsrBatch(small, smallIds, pool);
        for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
          hubBatch.run();
          lowBatch.run();
          smallBatch.run();
        }
        MemoryMetrics.Snapshot before = metrics.snapshot();
        long hubBytes = AllocationBudget.bytesPerIteration(hubBatch);
        long lowBytes = AllocationBudget.bytesPerIteration(lowBatch);
        long smallBytes = AllocationBudget.bytesPerIteration(smallBatch);
        MemoryMetrics.Snapshot after = metrics.snapshot();
        assertEquals(before.ownersAllocated(), after.ownersAllocated(), "native allocation");
        assertEquals(before.arenasCreated(), after.arenasCreated(), "arena creation");
        long budget =
            DataChunkPool.borrowShellBudgetBytes(projection.size())
                + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
        for (long measured : new long[] {hubBytes, lowBytes, smallBytes}) {
          assertTrue(measured <= budget, "CSR batch allocated " + measured + "; budget " + budget);
        }
        AllocationBudget.assertRowCountIndependent(
            "CSR expansion", smallBytes, hubBytes, ROW_COUNT_TOLERANCE_BYTES);
        assertTrue(hubBatch.children > smallBatch.children);

        long counted =
            AllocationBudget.bytesPerIteration(
                () -> {
                  if (lowScan.count(20_000, 20_000 + Limits.DEFAULT_VECTOR_CAPACITY) < 0) {
                    throw new AssertionError();
                  }
                });
        assertTrue(counted <= 16, "repeated range count allocated " + counted + " bytes per call");
      }
    }
  }

  /** Keeps every other row of each batch without reading a slot. */
  private static final class EveryOtherRow implements ScanRowFilter {

    @Override
    public boolean active() {
      return true;
    }

    @Override
    public int stages() {
      return 1;
    }

    @Override
    public boolean reads(int stage, int slot) {
      return false;
    }

    @Override
    public boolean reads(int slot) {
      return false;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      int passing = 0;
      for (int row = 0; row < count; row += 2) {
        kept[passing++] = row;
      }
      return passing;
    }
  }

  /**
   * Survivors of a scan predicate that sit a row apart decode the projected property through dense
   * spans in decode scratch and a gather, over windows whose short adjacent lists expand as one
   * neighbor run, with no native allocation and no heap array per batch.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void csrDenseSpanBatchesStayWithinTheBudget() {
    long[] lowDegree = new long[Limits.DEFAULT_VECTOR_CAPACITY];
    for (int i = 0; i < lowDegree.length; i++) {
      lowDegree[i] = 20_000 + i;
    }
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open();
        MemoryScope scope = MemoryScope.create("csr-span-budget", ScopeRole.WORKER)) {
      RelTable knows = opened.relTable("KNOWS");
      List<Integer> projection = List.of(0, 1, 2);
      List<VectorLayout> layouts = new ArrayList<>();
      layouts.add(VectorLayout.internalId());
      layouts.add(VectorLayout.internalId());
      layouts.add(Column.layoutOf(knows.columnType(2), "KNOWS", 2, knows.columnName(2)));
      try (RelTableScanState lowScan =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  projection,
                  null,
                  new EveryOtherRow(),
                  governor,
                  scope);
          DataChunk lowBound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunkPool pool =
              DataChunkPool.create(
                  "csr-span", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        pool.defineShape(layouts);
        ValueVector lowIds = boundBatch(lowBound, knows.srcTableId(), lowDegree, governor, scope);
        lowScan.init(lowIds);
        CsrBatch lowBatch = new CsrBatch(lowScan, lowIds, pool);
        for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
          lowBatch.run();
        }
        MemoryMetrics.Snapshot before = metrics.snapshot();
        long lowBytes = AllocationBudget.bytesPerIteration(lowBatch);
        MemoryMetrics.Snapshot after = metrics.snapshot();
        assertEquals(before.ownersAllocated(), after.ownersAllocated(), "native allocation");
        assertEquals(before.arenasCreated(), after.arenasCreated(), "arena creation");
        long budget =
            DataChunkPool.borrowShellBudgetBytes(projection.size())
                + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
        assertTrue(lowBytes <= budget, "span batch allocated " + lowBytes + "; budget " + budget);
        assertTrue(lowBatch.children > 0);
        assertTrue(
            lowScan.metrics().bytesCopied(CopyReason.DECODE) > 0,
            "the survivors decode through spans");
      }
    }
  }

  /**
   * The flat extend path - one bound node per bound batch, as {@code ScanRelTable} feeds it below
   * the planner's flatten - allocates nothing per bound node once warm: the bound and output views
   * are the vectors' reused shells, the batch reset touches only written validity, and the CSR
   * headers come from the node window kept across bound batches.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void oneNodeBoundBatchesAllocateNothingPerBoundNode() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open();
        MemoryScope scope = MemoryScope.create("csr-flat-budget", ScopeRole.WORKER)) {
      RelTable knows = opened.relTable("KNOWS");
      List<Integer> projection = List.of(0, 1, 2);
      List<VectorLayout> layouts = new ArrayList<>();
      layouts.add(VectorLayout.internalId());
      layouts.add(VectorLayout.internalId());
      layouts.add(Column.layoutOf(knows.columnType(2), "KNOWS", 2, knows.columnName(2)));
      try (RelTableScanState scan =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  projection,
                  governor,
                  scope);
          DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunk output = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        ValueVector ids =
            boundBatch(bound, knows.srcTableId(), new long[] {20_000}, governor, scope);
        for (int slot = 0; slot < layouts.size(); slot++) {
          output.setVector(
              slot,
              ValueVector.allocate(
                  layouts.get(slot), output.capacity(), output.state(), governor, scope));
        }
        long[] children = new long[1];
        int[] next = {0};
        java.lang.foreign.MemorySegment offsets = ids.idOffsetData();
        Runnable boundNode =
            () -> {
              // Ascending bound nodes, as a node scan feeds them, wrapping over a window of 2,048;
              // the offset is written in place, so the test itself allocates nothing.
              offsets.set(
                  io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG,
                  0,
                  20_000L + (next[0]++ & 2047));
              scan.init(ids);
              for (int produced = scan.next(output); produced >= 0; produced = scan.next(output)) {
                children[0] += produced;
              }
            };
        for (int i = 0; i < 4 * AllocationBudget.DEFAULT_WARMUP; i++) {
          boundNode.run();
        }
        MemoryMetrics.Snapshot before = metrics.snapshot();
        long bytes = AllocationBudget.bytesPerIteration(boundNode);
        MemoryMetrics.Snapshot after = metrics.snapshot();
        assertEquals(before.ownersAllocated(), after.ownersAllocated(), "native allocation");
        assertEquals(before.arenasCreated(), after.arenasCreated(), "arena creation");
        assertTrue(children[0] > 0, "the bound nodes have neighbours");
        assertTrue(bytes <= 16, "a one-node bound batch allocated " + bytes + " bytes");
      }
    }
  }

  /**
   * A CSR expansion with repeated absent relationship slots writes null rows of the installed
   * vectors within the same per-batch budget, independent of the row count, with no native
   * allocation per batch.
   */
  @Tag("allocation")
  @Test
  @Timeout(300)
  void csrExpansionWithAbsentSlotsStaysWithinTheBudget() {
    long[] hub = {7};
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open();
        MemoryScope scope = MemoryScope.create("csr-absent-budget", ScopeRole.WORKER)) {
      RelTable knows = opened.relTable("KNOWS");
      int absent = RelTableSource.ABSENT_COLUMN_ID;
      List<Integer> projection = List.of(0, absent, 2, absent);
      try (RelTableScanState hubScan =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  projection,
                  governor,
                  scope);
          RelTableScanState small =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  projection,
                  governor,
                  scope);
          DataChunk hubBound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunk smallBound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunkPool pool =
              DataChunkPool.create(
                  "csr-absent", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        pool.defineShape(installAbsent(hubScan.vectorLayouts()));
        ValueVector hubIds = boundBatch(hubBound, knows.srcTableId(), hub, governor, scope);
        ValueVector smallIds =
            boundBatch(smallBound, knows.srcTableId(), new long[] {3}, governor, scope);
        hubScan.init(hubIds);
        small.init(smallIds);
        CsrBatch hubBatch = new CsrBatch(hubScan, hubIds, pool);
        CsrBatch smallBatch = new CsrBatch(small, smallIds, pool);
        for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
          hubBatch.run();
          smallBatch.run();
        }
        MemoryMetrics.Snapshot before = metrics.snapshot();
        long hubBytes = AllocationBudget.bytesPerIteration(hubBatch);
        long smallBytes = AllocationBudget.bytesPerIteration(smallBatch);
        MemoryMetrics.Snapshot after = metrics.snapshot();
        assertEquals(before.ownersAllocated(), after.ownersAllocated(), "native allocation");
        assertEquals(before.arenasCreated(), after.arenasCreated(), "arena creation");
        long budget =
            DataChunkPool.borrowShellBudgetBytes(projection.size())
                + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
        for (long measured : new long[] {hubBytes, smallBytes}) {
          assertTrue(
              measured <= budget,
              "CSR batch with absent slots allocated " + measured + "; budget " + budget);
        }
        AllocationBudget.assertRowCountIndependent(
            "CSR expansion with absent slots", smallBytes, hubBytes, ROW_COUNT_TOLERANCE_BYTES);
        assertTrue(hubBatch.children > smallBatch.children);
      }
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void crossGroupExpansionAndCountsStayWithinTheGroupOpenBudget() {
    // Two bound parents with children in different CSR node groups: every batch serves one group,
    // so every batch reopens that group's header and projected columns.
    long[] sparse = {70_001, 150_005};
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open();
        MemoryScope scope = MemoryScope.create("csr-group-budget", ScopeRole.WORKER)) {
      RelTable knows = opened.relTable("KNOWS");
      long persons =
          MidScaleFixtures.longValue(
              MidScaleFixtures.object(MidScaleFixtures.manifest(), "nodeTables", "Person"), "rows");
      List<Integer> projection = List.of(0, 1, 2);
      List<VectorLayout> layouts = new ArrayList<>();
      layouts.add(VectorLayout.internalId());
      layouts.add(VectorLayout.internalId());
      layouts.add(Column.layoutOf(knows.columnType(2), "KNOWS", 2, knows.columnName(2)));
      try (RelTableScanState scan =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  projection,
                  governor,
                  scope);
          DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunkPool pool =
              DataChunkPool.create(
                  "csr-groups", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        pool.defineShape(layouts);
        ValueVector ids = boundBatch(bound, knows.srcTableId(), sparse, governor, scope);
        scan.init(ids);
        CsrBatch batch = new CsrBatch(scan, ids, pool);
        for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
          batch.run();
        }
        MemoryMetrics.Snapshot before = metrics.snapshot();
        long batchBytes = AllocationBudget.bytesPerIteration(batch);
        long[] alternate = {0};
        long degreeBytes =
            AllocationBudget.bytesPerIteration(
                () -> {
                  if (scan.degree(sparse[(int) (alternate[0]++ & 1)]) < 0) {
                    throw new AssertionError();
                  }
                });
        long countBytes =
            AllocationBudget.bytesPerIteration(
                () -> {
                  if (scan.count(0, persons) < 0) {
                    throw new AssertionError();
                  }
                });
        MemoryMetrics.Snapshot after = metrics.snapshot();
        assertEquals(before.ownersAllocated(), after.ownersAllocated(), "native allocation");
        assertEquals(before.arenasCreated(), after.arenasCreated(), "arena creation");
        long batchBudget =
            DataChunkPool.borrowShellBudgetBytes(projection.size())
                + NodeTableScanState.SCAN_STATE_BUDGET_BYTES
                + RelTableScanState.groupOpenBudgetBytes(2 + projection.size());
        assertTrue(
            batchBytes <= batchBudget,
            "group-switching CSR batch allocated " + batchBytes + "; budget " + batchBudget);
        // Degree and count open only the two header columns of each group they touch.
        long headerBudget = RelTableScanState.groupOpenBudgetBytes(2);
        assertTrue(
            degreeBytes <= headerBudget,
            "group-switching degree allocated " + degreeBytes + "; budget " + headerBudget);
        long groups = (persons + NativeFormat.NODE_GROUP_SIZE - 1) / NativeFormat.NODE_GROUP_SIZE;
        assertTrue(
            countBytes <= groups * headerBudget,
            "multi-group count allocated " + countBytes + "; budget " + groups * headerBudget);
        assertTrue(batch.children > 0);
      }
    }
  }

  /** The budget-side counters that any reservation or release would move. */
  private record BudgetCounters(
      MemoryMetrics.Snapshot query,
      MemoryMetrics.Snapshot cache,
      long pageCacheBytes,
      long executionBytes,
      long evictions,
      long totalBytes) {

    static BudgetCounters of(
        MemoryManager memory, MemoryMetrics queryMetrics, BufferManager pageCache) {
      MemoryStatus status = memory.status();
      return new BudgetCounters(
          queryMetrics.snapshot(),
          pageCache.governor().metrics().snapshot(),
          status.pool(MemoryPool.PAGE_CACHE).currentBytes(),
          status.pool(MemoryPool.EXECUTION).currentBytes(),
          status.pool(MemoryPool.PAGE_CACHE).evictionCount(),
          memory.totalBytes());
    }

    void assertUnchangedBy(BudgetCounters after, String what) {
      assertEquals(query.ownersAllocated(), after.query.ownersAllocated(), what + " query alloc");
      assertEquals(query.ownersReleased(), after.query.ownersReleased(), what + " query release");
      assertEquals(query.reservedBytes(), after.query.reservedBytes(), what + " query reserve");
      assertEquals(cache.ownersAllocated(), after.cache.ownersAllocated(), what + " cache growth");
      assertEquals(cache.ownersReleased(), after.cache.ownersReleased(), what + " cache release");
      assertEquals(pageCacheBytes, after.pageCacheBytes, what + " PAGE_CACHE bytes");
      assertEquals(executionBytes, after.executionBytes, what + " EXECUTION bytes");
      assertEquals(evictions, after.evictions, what + " evictions");
      assertEquals(totalBytes, after.totalBytes, what + " budget bytes");
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void warmSharedCacheBatchesMakeNoBudgetCall(@TempDir Path dir) throws Exception {
    MemoryManager memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(30));
    MemoryMetrics queryMetrics = new MemoryMetrics();
    MemoryGovernor governor =
        MemoryGovernor.child(memory, MemoryPool.EXECUTION, "query", 1L << 28, 0, queryMetrics);
    List<Integer> projection = List.of(-1, 0, 1, 2);
    try (SyntheticScanTable.Opened large =
            table(dir.resolve("warm"), "warm", 2 * Limits.DEFAULT_VECTOR_CAPACITY);
        BufferManager pageCache = TestPageCaches.open(large.file(), memory);
        MemoryScope scope = MemoryScope.create("warm-node-budget", ScopeRole.WORKER)) {
      NodeTable table = NodeTable.open(large.entry(), large.storage(), pageCache);
      try (NodeTableScanState scan =
              table.scan(large.file().acquireReadSnapshot(), projection, governor, scope);
          DataChunkPool pool =
              DataChunkPool.create("warm", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        pool.defineShape(scan.vectorLayouts());
        NodeBatch batch = new NodeBatch(scan, pool);
        for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
          batch.run();
        }
        long loads = pageCache.status().loads();
        BudgetCounters before = BudgetCounters.of(memory, queryMetrics, pageCache);
        long bytes = AllocationBudget.bytesPerIteration(batch);
        before.assertUnchangedBy(BudgetCounters.of(memory, queryMetrics, pageCache), "node scan");
        assertEquals(loads, pageCache.status().loads(), "warm batches read no page");
        assertEquals(0, pageCache.status().outstandingPins());
        long budget =
            DataChunkPool.borrowShellBudgetBytes(projection.size())
                + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
        assertTrue(bytes <= budget, "warm node batch allocated " + bytes + "; budget " + budget);
      }
    } finally {
      governor.close();
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void warmSharedCacheExpansionMakesNoBudgetCall() {
    MemoryManager memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(30));
    MemoryMetrics queryMetrics = new MemoryMetrics();
    MemoryGovernor governor =
        MemoryGovernor.child(memory, MemoryPool.EXECUTION, "query", 1L << 28, 0, queryMetrics);
    long[] lowDegree = new long[Limits.DEFAULT_VECTOR_CAPACITY];
    for (int i = 0; i < lowDegree.length; i++) {
      lowDegree[i] = 20_000 + i;
    }
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open();
        BufferManager pageCache = TestPageCaches.open(opened.file(), memory);
        MemoryScope scope = MemoryScope.create("warm-csr-budget", ScopeRole.WORKER)) {
      RelTable knows = opened.relTable("KNOWS", pageCache);
      List<Integer> projection = List.of(0, 1, 2);
      List<VectorLayout> layouts = new ArrayList<>();
      layouts.add(VectorLayout.internalId());
      layouts.add(VectorLayout.internalId());
      layouts.add(Column.layoutOf(knows.columnType(2), "KNOWS", 2, knows.columnName(2)));
      try (RelTableScanState scan =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  projection,
                  governor,
                  scope);
          DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunkPool pool =
              DataChunkPool.create(
                  "warm-csr", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        pool.defineShape(layouts);
        ValueVector ids = boundBatch(bound, knows.srcTableId(), lowDegree, governor, scope);
        scan.init(ids);
        CsrBatch batch = new CsrBatch(scan, ids, pool);
        for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
          batch.run();
        }
        long loads = pageCache.status().loads();
        BudgetCounters before = BudgetCounters.of(memory, queryMetrics, pageCache);
        long bytes = AllocationBudget.bytesPerIteration(batch);
        before.assertUnchangedBy(
            BudgetCounters.of(memory, queryMetrics, pageCache), "CSR expansion");
        assertEquals(loads, pageCache.status().loads(), "warm batches read no page");
        // An expansion window holds at most the scan's pin capacity across bound batches.
        assertTrue(pageCache.status().outstandingPins() <= scan.frames().capacity());
        long budget =
            DataChunkPool.borrowShellBudgetBytes(projection.size())
                + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
        assertTrue(bytes <= budget, "warm CSR batch allocated " + bytes + "; budget " + budget);
      }
      assertEquals(
          0, pageCache.status().outstandingPins(), "closing the scan returns its window's pins");
    } finally {
      governor.close();
    }
  }
}
