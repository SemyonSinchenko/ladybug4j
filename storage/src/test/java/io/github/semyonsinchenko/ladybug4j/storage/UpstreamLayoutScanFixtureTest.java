package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.model.StringRangePredicate;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Two native {@code v0.22.1} layouts. {@code constant-dictionary-db}: STRING dictionaries whose
 * data bytes are one repeated byte, which native writes as a CONSTANT data body without pages, read
 * as copies of that byte through value decode and through byte-range predicates. {@code
 * deleted-prefix-db}: node groups whose rows were all deleted before a checkpoint start their first
 * chunked group at the old row count; the rows below it are deleted offsets that no scan, range,
 * mask or lookup returns. Expected values are the generator's recipe, which it checked against
 * liblbug.
 */
class UpstreamLayoutScanFixtureTest {

  private static final String CONSTANT_DB = "constant-dictionary-db";
  private static final String DELETED_DB = "deleted-prefix-db";
  private static final int F_ROWS = 3000;
  private static final int RUNS = 40;
  private static final long FIRST_KEPT = 5000;
  private static final int KEPT = 3000;
  private static final String[] CODES = {"a", "aa", "aaa", "", null};

  private MemoryScope scope;
  private MemoryGovernor governor;
  private final List<DataChunk> chunks = new ArrayList<>();

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("upstream-layout-scan", ScopeRole.QUERY);
    governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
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
  void constantDictionaryBodiesDecodeAsTheirRepeatedByte() {
    List<List<Object>> want = new ArrayList<>();
    for (int i = 0; i < F_ROWS; i++) {
      want.add(Arrays.asList((long) i, "Y", CODES[i % 5], i % 2 == 1 ? "Y" : "N", tags(i)));
    }
    assertEquals(want, scanAll(CONSTANT_DB, "F", List.of(0, 1, 2, 3, 4)));
    List<List<Object>> runs = new ArrayList<>();
    for (int i = 0; i < RUNS; i++) {
      runs.add(Arrays.asList((long) i, "z".repeat(i + 1)));
    }
    runs.add(Arrays.asList((long) RUNS, null));
    assertEquals(runs, scanAll(CONSTANT_DB, "G", List.of(0, 1)));
    assertEquals(List.of(List.of("A")), scanAll(CONSTANT_DB, "K", List.of(0)));
  }

  @Test
  void aByteRangePredicateReadsTheConstantBodyInPlace() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(CONSTANT_DB, "G")) {
      LongRuns filter = new LongRuns(10);
      List<Object> kept = new ArrayList<>();
      try (NodeTableScanState scan =
          opened
              .table()
              .scan(
                  opened.file().acquireReadSnapshot(),
                  List.of(1, 0),
                  Map.of(),
                  null,
                  filter,
                  governor,
                  scope)) {
        DataChunk chunk = chunkFor(scan.vectorLayouts());
        while (scan.next(chunk)) {
          for (int i = 0; i < chunk.rowCount(); i++) {
            kept.add(
                NestedTestValues.read(
                    chunk.vector(1).view(), chunk.state().selection().positionAt(i)));
          }
        }
      }
      List<Object> want = new ArrayList<>();
      for (long id = 9; id < RUNS; id++) {
        want.add(id);
      }
      assertEquals(want, kept);
      assertTrue(filter.inPlaceRows > 0, "the predicate never ran on the stored bytes");
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @Test
  void aDeletedPrefixScansOnlyTheRowsAfterIt() {
    List<List<Object>> want = new ArrayList<>();
    for (int i = 0; i < KEPT; i++) {
      want.add(
          Arrays.asList(
              10_000L + i, "y" + (10_000 + i), new InternalId(tableId("N"), FIRST_KEPT + i)));
    }
    assertEquals(want, scanAll(DELETED_DB, "N", List.of(0, 1, NodeTable.INTERNAL_ID_COLUMN_ID)));
    assertEquals(List.of(), scanAll(DELETED_DB, "D", List.of(0)));
  }

  @Test
  void rangesMasksAndLookupsBelowTheStartFindNothing() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DELETED_DB, "N")) {
      NodeTable table = opened.table();
      assertEquals(FIRST_KEPT + KEPT, table.cardinality());
      assertFalse(table.isVisible(FIRST_KEPT - 1));
      assertTrue(table.isVisible(FIRST_KEPT));
      List<Integer> columns = List.of(0, NodeTable.INTERNAL_ID_COLUMN_ID);
      try (NodeTableScanState scan =
          table.scan(opened.file().acquireReadSnapshot(), columns, governor, scope)) {
        DataChunk chunk = chunkFor(scan.vectorLayouts());
        assertEquals(List.of(), offsets(scan, chunk, 0, 2048));
        assertEquals(range(FIRST_KEPT, 6144), offsets(scan, chunk, 4096, 6144));
        assertEquals(range(6144, FIRST_KEPT + KEPT), offsets(scan, chunk, 6144, 8000));
        assertFalse(scan.lookup(FIRST_KEPT - 1, chunk));
        assertFalse(scan.lookup(0, chunk));
        assertTrue(scan.lookup(FIRST_KEPT, chunk));
        assertEquals(10_000L, chunk.vector(0).getLong(0));
      }
      try (SemiMask mask = SemiMask.create(table.cardinality() - 1, governor, scope)) {
        for (long offset : new long[] {17, FIRST_KEPT - 1, FIRST_KEPT, FIRST_KEPT + KEPT - 1}) {
          mask.mask(offset);
        }
        mask.enable();
        List<Long> seen = new ArrayList<>();
        try (NodeTableScanState scan =
            table.scan(
                opened.file().acquireReadSnapshot(),
                columns,
                Map.of(),
                mask,
                null,
                governor,
                scope)) {
          DataChunk chunk = chunkFor(scan.vectorLayouts());
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              seen.add(chunk.vector(1).getId(chunk.state().selection().positionAt(i)).offset());
            }
          }
        }
        assertEquals(List.of(FIRST_KEPT, FIRST_KEPT + KEPT - 1), seen);
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DELETED_DB, "D")) {
      assertEquals(100, opened.table().cardinality());
      assertFalse(opened.table().isVisible(99));
    }
  }

  /**
   * A warmed scan of F's flat constant dictionaries (a flag and codes of several lengths) allocates
   * nothing per batch, and a warmed scan of its list of constant strings allocates per batch only
   * the list's shells, the same for the 2,048-row first batch as for the 952-row second one.
   */
  @Test
  @Tag(AllocationBudget.TAG)
  void aConstantDictionaryScanAllocatesNothingPerRowOrFlatBatch() {
    long tolerance = AllocationBudget.TOLERANCE_OBJECTS * AllocationBudget.OBJECT_BYTES;
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(CONSTANT_DB, "F")) {
      long[] flat = batchBytes(opened, List.of(1, 2));
      AllocationBudget.assertSteadyState(
          "flat constant dictionary scan per batch", tolerance, 0, () -> flat[1]);
      long[] list = batchBytes(opened, List.of(4));
      AllocationBudget.assertRowCountIndependent(
          "constant dictionary list scan per batch", list[0], list[1], tolerance);
    }
  }

  /** Warmed bytes of the first batch (2,048 rows) and of the second (952 rows) of {@code F}. */
  private long[] batchBytes(NodeScanFixtures.Opened opened, List<Integer> projection) {
    try (NodeTableScanState scan =
        opened.table().scan(opened.file().acquireReadSnapshot(), projection, governor, scope)) {
      DataChunk chunk = chunkFor(scan.vectorLayouts());
      long first =
          AllocationBudget.bytesPerIteration(
              2_000, 2_000, () -> drain(scan, chunk, 0, Limits.DEFAULT_VECTOR_CAPACITY));
      long both =
          AllocationBudget.bytesPerIteration(2_000, 2_000, () -> drain(scan, chunk, 0, F_ROWS));
      return new long[] {first, both - first};
    }
  }

  /**
   * Keeps rows whose value is at least {@code minLength} bytes of {@code 'z'}, checking every
   * stored byte. Only the byte-range form may run: {@link #filter} fails the test.
   */
  private static final class LongRuns implements ScanRowFilter {
    private final int minLength;
    private long inPlaceRows;

    LongRuns(int minLength) {
      this.minLength = minLength;
    }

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
      return slot == 0;
    }

    @Override
    public boolean reads(int slot) {
      return slot == 0;
    }

    @Override
    public int dictionarySlot(int stage) {
      return 0;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      throw new AssertionError("the byte-range form was not used");
    }

    @Override
    public int filterValues(int stage, DataChunk output, int count, int[] kept) {
      throw new AssertionError("the byte-range form was not used");
    }

    @Override
    public StringRangePredicate rangePredicate(int stage) {
      return (bytes, bytesStart, ranges, validity, validityBase, from, to, kept, passing) -> {
        for (int row = from; row < to; row++) {
          long bit = validityBase + row;
          if ((validity.get(ValueLayout.JAVA_LONG_UNALIGNED, (bit >>> 6) * 8) >>> (bit & 63) & 1)
              == 0) {
            continue;
          }
          long start = ranges.get(ValueLayout.JAVA_LONG_UNALIGNED, (long) row * 16);
          long end = ranges.get(ValueLayout.JAVA_LONG_UNALIGNED, (long) row * 16 + 8);
          inPlaceRows++;
          if (end - start >= minLength && allZ(bytes, start - bytesStart, end - bytesStart)) {
            kept[passing++] = row;
          }
        }
        return passing;
      };
    }

    private static boolean allZ(MemorySegment bytes, long from, long to) {
      for (long at = from; at < to; at++) {
        if (bytes.get(ValueLayout.JAVA_BYTE, at) != 'z') {
          return false;
        }
      }
      return true;
    }
  }

  private static List<Object> tags(int i) {
    if (i % 4 == 3) {
      return null;
    }
    List<Object> tags = new ArrayList<>();
    for (int j = 0; j < i % 4; j++) {
      tags.add("x".repeat(1 + (i + j) % 3));
    }
    return tags;
  }

  private static List<Long> range(long from, long to) {
    List<Long> out = new ArrayList<>();
    for (long offset = from; offset < to; offset++) {
      out.add(offset);
    }
    return out;
  }

  private static long tableId(String table) {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DELETED_DB, table)) {
      return opened.table().tableId();
    }
  }

  private static List<Long> offsets(
      NodeTableScanState scan, DataChunk chunk, long startOffset, long endOffset) {
    scan.openRange(startOffset, endOffset, 0, 1);
    List<Long> out = new ArrayList<>();
    while (scan.next(chunk)) {
      for (int i = 0; i < chunk.rowCount(); i++) {
        out.add(chunk.vector(1).getId(chunk.state().selection().positionAt(i)).offset());
      }
    }
    return out;
  }

  private static void drain(
      NodeTableScanState scan, DataChunk chunk, long startOffset, long endOffset) {
    scan.openRange(startOffset, endOffset, 0, 1);
    while (scan.next(chunk)) {
      // Decoding is the work measured.
    }
  }

  private List<List<Object>> scanAll(String database, String table, List<Integer> columns) {
    List<List<Object>> rows = new ArrayList<>();
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(database, table);
        NodeTableScanState scan =
            opened.table().scan(opened.file().acquireReadSnapshot(), columns, governor, scope)) {
      DataChunk chunk = chunkFor(scan.vectorLayouts());
      while (scan.next(chunk)) {
        for (int i = 0; i < chunk.rowCount(); i++) {
          int row = chunk.state().selection().positionAt(i);
          List<Object> values = new ArrayList<>();
          for (int c = 0; c < columns.size(); c++) {
            values.add(NestedTestValues.read(chunk.vector(c).view(), row));
          }
          rows.add(values);
        }
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
    return rows;
  }

  private DataChunk chunkFor(List<VectorLayout> layouts) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    chunks.add(chunk);
    for (int slot = 0; slot < layouts.size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              layouts.get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }
}
