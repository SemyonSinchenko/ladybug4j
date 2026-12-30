package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The nested relationship properties of the native {@code nested-rel-db} (STRUCT, DOUBLE[3],
 * INT64[], STRING[], MAP, UNION, a struct of a struct, an array and a list, and DOUBLE[300]) decode
 * at their CSR data rows to the committed recipe values, after the native SET updates that rewrote
 * some lists past the checkpointed ones: in both stored directions, across the 2,100-row list that
 * spans two batches, and at the scattered rows a neighbour semi-mask keeps.
 */
class RelNestedScanFixtureTest {

  private static final String DB = "nested-rel-db";
  private static final int NODES = 2500;

  private MemoryScope scope;
  private MemoryGovernor governor;
  private final List<DataChunk> chunks = new ArrayList<>();

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("rel-nested-scan", ScopeRole.QUERY);
    governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    for (DataChunk chunk : chunks) {
      chunk.close();
    }
    chunks.clear();
    scope.close();
  }

  @Test
  void everyNestedPropertyEqualsTheRecipeInBothDirections() {
    List<List<Object>> expected = rows("rows");
    try (CsrFixtures.Opened opened = CsrFixtures.open(DB, "R")) {
      RelTable table = opened.table();
      for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
        Map<Long, List<Object>> scanned = scanAll(table, direction, allColumns(table), null);
        assertEquals(expected.size(), scanned.size(), direction.lowerName());
        for (List<Object> want : expected) {
          long k = (Long) want.get(2);
          assertRow(table, direction, want, scanned.get(k), "R " + direction.lowerName());
        }
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @Test
  void theHubListSpansTwoBatches() {
    List<List<Object>> expected = rows("rows");
    try (CsrFixtures.Opened opened = CsrFixtures.open(DB, "R")) {
      RelTable table = opened.table();
      List<Integer> projection = allColumns(table);
      int batches = 0;
      int rows = 0;
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, projection, governor, scope)) {
        DataChunk out = outputFor(table, projection);
        scan.init(boundVector(table.srcTableId(), new long[] {0}));
        for (int count = scan.next(out); count >= 0; count = scan.next(out)) {
          batches++;
          for (int i = 0; i < count; i++, rows++) {
            // The hub's relationships are k = 0..2099 in list order.
            assertRow(
                table, RelDirection.FWD, expected.get(rows), row(out, 0, i), "hub row " + rows);
          }
        }
      }
      assertEquals(2100, rows);
      assertEquals(2, batches);
    }
  }

  /**
   * The schema-sized shell allowance of one batch of all seven nested columns: the list and struct
   * readers open a few write views per nesting level and batch (about 2,800 bytes measured); the
   * CSR rows become their positions in reused scratch.
   */
  private static final long NESTED_SHELL_BYTES_PER_BATCH = 4096;

  /**
   * A warmed scan of every nested column allocates within the schema-sized shell allowance per
   * batch over the hub's two batches of long runs. Over scattered one- and two-row runs, a batch of
   * about 1,200 rows of the numeric nested columns (DOUBLE[3], INT64[]) allocates the same as one
   * of about 120: nothing per row. A STRING leaf inside a nested column still opens one write view
   * per run of the shared list and struct readers, on node and relationship scans alike; draft 477
   * holds that gap.
   */
  @Tag(AllocationBudget.TAG)
  @Test
  void aWarmedNestedScanAllocatesAShellAllowancePerBatchAndNothingPerRow() {
    try (CsrFixtures.Opened opened = CsrFixtures.open(DB, "R")) {
      RelTable table = opened.table();
      long source = table.srcTableId();
      List<Integer> all = allColumns(table);
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, all, governor, scope)) {
        // Node 0 holds the 2,100-row hub list.
        bytesPerBatch(scan, outputFor(table, all), boundVector(source, new long[] {0}), 2);
      }
      List<Integer> numeric = List.of(0, 1, 2, 4, 5);
      try (RelTableScanState scan =
          table.scan(TestReads.snapshot(table), RelDirection.FWD, numeric, governor, scope)) {
        DataChunk out = outputFor(table, numeric);
        // Odd nodes hold one relationship, two with a self edge.
        long few = bytesPerBatch(scan, out, boundVector(source, oddNodes(100)), 1);
        long many = bytesPerBatch(scan, out, boundVector(source, oddNodes(1000)), 1);
        AllocationBudget.assertRowCountIndependent(
            "scattered nested relationship scan batch",
            few,
            many,
            (long) AllocationBudget.TOLERANCE_OBJECTS * AllocationBudget.OBJECT_BYTES);
      }
    }
  }

  private static long[] oddNodes(int count) {
    long[] nodes = new long[count];
    for (int i = 0; i < count; i++) {
      nodes[i] = 2L * i + 1;
    }
    return nodes;
  }

  /** Steady-state heap bytes per batch of draining {@code bound}, {@code batches} per drain. */
  private static long bytesPerBatch(
      RelTableScanState scan, DataChunk out, ValueVector bound, int batches) {
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
    Runnable drain =
        () -> {
          scan.init(bound);
          int served = 0;
          while (scan.next(out) >= 0) {
            served++;
          }
          assertEquals(batches, served);
        };
    return AllocationBudget.assertSteadyState(
        "nested relationship scan of " + batches + "-batch lists",
        NESTED_SHELL_BYTES_PER_BATCH,
        20,
        () -> {
          long before = threads.getCurrentThreadAllocatedBytes();
          for (int i = 0; i < 20; i++) {
            drain.run();
          }
          long middle = threads.getCurrentThreadAllocatedBytes();
          for (int i = 0; i < 40; i++) {
            drain.run();
          }
          long after = threads.getCurrentThreadAllocatedBytes();
          return Math.max(0, (after - middle) - (middle - before)) / (20L * batches);
        });
  }

  @Test
  void aNeighbourMaskDecodesOnlyTheKeptScatteredRows() {
    List<List<Object>> expected = rows("rows");
    try (CsrFixtures.Opened opened = CsrFixtures.open(DB, "R")) {
      RelTable table = opened.table();
      SemiMask mask = TestSemiMasks.create(NODES - 1);
      for (long node = 0; node < NODES; node++) {
        if (node % 3 != 0) {
          mask.mask(node);
        }
      }
      mask.enable();
      Map<Long, List<Object>> scanned =
          scanAll(table, RelDirection.FWD, List.of(0, 1, 2, 5, 8, 9), mask);
      int kept = 0;
      for (List<Object> want : expected) {
        long dst = (Long) want.get(1);
        long k = (Long) want.get(2);
        if (dst % 3 == 0) {
          assertTrue(!scanned.containsKey(k), "masked neighbour of k " + k);
          continue;
        }
        kept++;
        List<Object> got = scanned.get(k);
        // Slots: neighbour, _ID, k, l (column 5), u (column 8), nst (column 9).
        for (int[] pair : new int[][] {{5, 3}, {8, 4}, {9, 5}}) {
          assertEquals(
              expected(want.get(pair[0]), table.columnType(pair[0]).type()),
              got.get(pair[1]),
              table.columnName(pair[0]) + " k " + k);
        }
      }
      assertEquals(kept, scanned.size());
    }
  }

  @Test
  void threeHundredDoubleArraysDecode() {
    List<List<Object>> expected = rows("bigRows");
    try (CsrFixtures.Opened opened = CsrFixtures.open(DB, "BIG")) {
      RelTable table = opened.table();
      assertEquals(
          VectorLayout.Form.FIXED_LIST, table.scanVectorLayouts(new int[] {3}).getFirst().form());
      Map<Long, List<Object>> scanned = scanAll(table, RelDirection.FWD, List.of(0, 1, 2, 3), null);
      assertEquals(expected.size(), scanned.size());
      for (List<Object> want : expected) {
        List<Object> got = scanned.get((Long) want.get(2));
        assertEquals(want.get(0), got.get(got.size() - 1), "source");
        assertEquals(
            expected(want.get(3), table.columnType(3).type()), got.get(3), "v k " + want.get(2));
      }
    }
  }

  /**
   * The recipe value in the {@link NestedTestValues} form; that reader returns a DOUBLE leaf as its
   * raw IEEE bits, so recipe doubles compare as bits.
   */
  private static Object expected(
      Object json, io.github.semyonsinchenko.ladybug4j.common.types.LogicalType type) {
    return doubleBits(StructScanFixtureTest.convert(json, type));
  }

  private static Object doubleBits(Object value) {
    if (value instanceof Double d) {
      return Double.doubleToRawLongBits(d);
    }
    if (value instanceof List<?> list) {
      List<Object> out = new ArrayList<>(list.size());
      for (Object element : list) {
        out.add(doubleBits(element));
      }
      return out;
    }
    return value;
  }

  /** Compares one scanned row (projection of every column, then the bound offset) to the recipe. */
  private static void assertRow(
      RelTable table, RelDirection direction, List<Object> want, List<Object> got, String label) {
    long src = (Long) want.get(0);
    long dst = (Long) want.get(1);
    long k = (Long) want.get(2);
    assertEquals(
        direction == RelDirection.FWD ? dst : src, got.get(0), label + " neighbour k " + k);
    assertEquals(direction == RelDirection.FWD ? src : dst, got.getLast(), label + " bound k " + k);
    assertEquals(k, got.get(2), label + " k");
    for (int column = 3; column < table.columnCount(); column++) {
      assertEquals(
          expected(want.get(column), table.columnType(column).type()),
          got.get(column),
          label + " " + table.columnName(column) + " k " + k);
    }
  }

  /**
   * Scans every bound node of {@code direction} with {@code projection} (column 2, {@code k},
   * included) and returns each relationship's decoded slots followed by its bound offset, by k.
   */
  private Map<Long, List<Object>> scanAll(
      RelTable table, RelDirection direction, List<Integer> projection, SemiMask mask) {
    Map<Long, List<Object>> byK = new TreeMap<>();
    int kSlot = projection.indexOf(2);
    long boundTable = direction == RelDirection.FWD ? table.srcTableId() : table.dstTableId();
    try (RelTableScanState scan =
        table.scan(TestReads.snapshot(table), direction, projection, mask, null, governor, scope)) {
      DataChunk out = outputFor(table, projection);
      for (long first = 0; first < NODES; first += Limits.DEFAULT_VECTOR_CAPACITY) {
        int bound = (int) Math.min(Limits.DEFAULT_VECTOR_CAPACITY, NODES - first);
        long[] offsets = new long[bound];
        for (int i = 0; i < bound; i++) {
          offsets[i] = first + i;
        }
        scan.init(boundVector(boundTable, offsets));
        for (int count = scan.next(out); count >= 0; count = scan.next(out)) {
          for (int parent = 0; parent < scan.servedParentCount(); parent++) {
            long boundOffset = offsets[scan.servedParentPositions()[parent]];
            for (long i = scan.prefixOffsets()[parent]; i < scan.prefixOffsets()[parent + 1]; i++) {
              List<Object> row = row(out, boundOffset, (int) i);
              byK.put((Long) row.get(kSlot), row);
            }
          }
        }
      }
    }
    return byK;
  }

  private static List<Object> row(DataChunk out, long boundOffset, int i) {
    List<Object> row = new ArrayList<>();
    for (int slot = 0; slot < out.vectorSlots(); slot++) {
      ValueVector vector = out.vector(slot);
      if (vector.layout().form() == VectorLayout.Form.INTERNAL_ID) {
        row.add(vector.getId(i).offset());
      } else {
        row.add(NestedTestValues.read(vector.view(), i));
      }
    }
    row.add(boundOffset);
    return row;
  }

  private static List<Integer> allColumns(RelTable table) {
    List<Integer> ids = new ArrayList<>();
    for (int column = 0; column < table.columnCount(); column++) {
      ids.add(column);
    }
    return ids;
  }

  private ValueVector boundVector(long tableId, long[] offsets) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    ValueVector ids =
        ValueVector.allocate(
            VectorLayout.internalId(), chunk.capacity(), chunk.state(), governor, scope);
    chunk.setVector(0, ids);
    chunk.reset(offsets.length);
    for (int i = 0; i < offsets.length; i++) {
      ids.setId(i, new InternalId(tableId, offsets[i]));
    }
    chunks.add(chunk);
    return ids;
  }

  private DataChunk outputFor(RelTable table, List<Integer> projection) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    chunks.add(chunk);
    int[] ids = projection.stream().mapToInt(Integer::intValue).toArray();
    List<VectorLayout> layouts = table.scanVectorLayouts(ids);
    for (int slot = 0; slot < layouts.size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              layouts.get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  @SuppressWarnings("unchecked")
  private static List<List<Object>> rows(String key) {
    Map<String, Object> doc =
        (Map<String, Object>)
            NodeScanFixtures.MiniJson.parse(
                CsrFixtures.root().resolve(DB + "/expected-values.json"));
    assertEquals("ladybug4j.nested-rel-expected-values/1", doc.get("schema"));
    return (List<List<Object>>) (List<?>) doc.get(key);
  }
}
