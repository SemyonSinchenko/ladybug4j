package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.model.ServedParentRuns;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Scan predicates over relationship properties: the property slot decodes first, the rows that fail
 * are dropped with their neighbor IDs, parents left without rows are no longer served, and the
 * emitted rows equal an unfiltered scan followed by the same filter.
 */
class RelScanRowFilterTest {

  private static final int DST_ROWS = 50;

  /** Keeps rows whose int64 property in slot 2 passes {@code keep}. */
  private record PropertyFilter(LongPredicate keep) implements ScanRowFilter {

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
      return reads(slot);
    }

    @Override
    public boolean reads(int slot) {
      return slot == 2;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      VectorView view = output.vector(2).view();
      int passing = 0;
      for (int row = 0; row < count; row++) {
        if (view.isValid(row) && keep.test(view.getLong(row))) {
          kept[passing++] = row;
        }
      }
      return passing;
    }
  }

  /**
   * {@link PropertyFilter} that also declares the neighbor slot read, so the scan must decode
   * neighbor IDs before the predicates; the filter itself reads only slot 2.
   */
  private record NeighborReadingFilter(LongPredicate keep) implements ScanRowFilter {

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
      return reads(slot);
    }

    @Override
    public boolean reads(int slot) {
      return slot == 0 || slot == 2;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      return new PropertyFilter(keep).filter(stage, output, count, kept);
    }
  }

  /** Two stages over the int64 property in slot 2; a null value fails both. */
  private record TwoStageFilter(LongPredicate first, LongPredicate second)
      implements ScanRowFilter {

    @Override
    public boolean active() {
      return true;
    }

    @Override
    public int stages() {
      return 2;
    }

    @Override
    public boolean reads(int stage, int slot) {
      return reads(slot);
    }

    @Override
    public boolean reads(int slot) {
      return slot == 2;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      VectorView view = output.vector(2).view();
      LongPredicate keep = stage == 0 ? first : second;
      int passing = 0;
      for (int row = 0; row < count; row++) {
        if (view.isValid(row) && keep.test(view.getLong(row))) {
          kept[passing++] = row;
        }
      }
      return passing;
    }
  }

  /** Node 1 has 3000 neighbors (two batches), nodes 2-4 have 1, 4 and 2, node 0 has none. */
  private static long[][] lists() {
    long[] many = new long[3000];
    for (int i = 0; i < many.length; i++) {
      many[i] = i % DST_ROWS;
    }
    return new long[][] {{}, many, {7}, {1, 2, 3, 4}, {5, 6}};
  }

  /** Every emitted row as "parent neighbor property", with the packed slices checked per batch. */
  private static List<String> scan(
      RelTable table, MemoryGovernor governor, MemoryScope scope, ScanRowFilter filter) {
    return scan(table, governor, scope, filter, new long[1]);
  }

  /** As above; {@code compacted[0]} receives the bytes the scan compacted instead of decoding. */
  private static List<String> scan(
      RelTable table,
      MemoryGovernor governor,
      MemoryScope scope,
      ScanRowFilter filter,
      long[] compacted) {
    List<String> rows = new ArrayList<>();
    DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    try (RelTableScanState scan =
        table.scan(
            TestReads.snapshot(table),
            RelDirection.FWD,
            List.of(0, 1, 2),
            null,
            filter,
            governor,
            scope)) {
      ValueVector ids =
          ValueVector.allocate(
              VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
      bound.setVector(0, ids);
      bound.reset(5);
      for (int i = 0; i < 5; i++) {
        ids.setId(i, new InternalId(table.srcTableId(), i));
      }
      List<VectorLayout> layouts = scan.vectorLayouts();
      for (int slot = 0; slot < layouts.size(); slot++) {
        out.setVector(
            slot,
            ValueVector.allocate(layouts.get(slot), out.capacity(), out.state(), governor, scope));
      }
      scan.init(ids);
      while (true) {
        int count = scan.next(out);
        if (count < 0) {
          break;
        }
        assertTrue(count > 0, "no empty batch is published");
        PackedChildSlices packed = out.state().packedSlices();
        assertEquals(count, packed.childCount());
        VectorView neighbors = out.vector(0).view();
        VectorView property = out.vector(2).view();
        for (int parent = 0; parent < packed.parentCount(); parent++) {
          assertTrue(packed.parentChildCount(parent) > 0, "a served parent has rows");
          int start = (int) packed.parentChildStart(parent);
          int end = start + (int) packed.parentChildCount(parent);
          for (int child = start; child < end; child++) {
            rows.add(
                packed.parentPosition(parent)
                    + " "
                    + neighbors.offsetAt(child)
                    + " "
                    + (property.isValid(child) ? property.getLong(child) : "null"));
          }
        }
      }
      compacted[0] = scan.metrics().bytesCopied(CopyReason.COMPACT);
      if (compacted.length > 1) {
        compacted[1] = scan.metrics().valuesDecoded();
      }
      return rows;
    } finally {
      bound.close();
      out.close();
    }
  }

  @Test
  void droppedRowsLeaveTheirParentsAndNeighborsBehind(@TempDir Path tempDir) {
    try (MemoryScope scope = MemoryScope.create("rel-row-filter", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("rowfilter", 18, 2, 3)
                .direction(RelDirection.FWD, lists())
                .rows(5, DST_ROWS)
                .property("w", SyntheticScanTable.INT64_TYPE)
                .nextRelOffset(3007)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      List<String> all = scan(table, governor, scope, null);
      assertEquals(3007, all.size());
      for (long modulus : new long[] {4, 1_000_000}) {
        LongPredicate keep = value -> value % modulus == 1;
        List<String> expected = new ArrayList<>();
        for (String row : all) {
          if (keep.test(Long.parseLong(row.substring(row.lastIndexOf(' ') + 1)))) {
            expected.add(row);
          }
        }
        assertEquals(expected, scan(table, governor, scope, new PropertyFilter(keep)));
      }
      assertTrue(scan(table, governor, scope, new PropertyFilter(value -> false)).isEmpty());
      assertEquals(all, scan(table, governor, scope, new PropertyFilter(value -> true)));
    }
  }

  @Test
  void neighborIdsDecodeOnlyAtTheRowsThePredicatesKeep(@TempDir Path tempDir) {
    try (MemoryScope scope = MemoryScope.create("rel-row-filter-late-neighbors", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("rowfilter4", 18, 2, 3)
                .direction(RelDirection.FWD, lists())
                .rows(5, DST_ROWS)
                .property("w", SyntheticScanTable.INT64_TYPE)
                .nextRelOffset(3007)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      for (long modulus : new long[] {4, 1_000_000}) {
        LongPredicate keep = value -> value % modulus == 1;
        long[] late = new long[2];
        long[] early = new long[2];
        List<String> lateRows = scan(table, governor, scope, new PropertyFilter(keep), late);
        List<String> earlyRows =
            scan(table, governor, scope, new NeighborReadingFilter(keep), early);
        assertEquals(earlyRows, lateRows);
        assertTrue(early[1] > late[1], "modulus " + modulus + ": fewer values decoded");
      }
      // Without a stage reading them, the neighbor IDs of dropped rows are never decoded.
      long[] late = new long[2];
      long[] early = new long[2];
      assertTrue(scan(table, governor, scope, new PropertyFilter(value -> false), late).isEmpty());
      assertTrue(
          scan(table, governor, scope, new NeighborReadingFilter(value -> false), early).isEmpty());
      assertTrue(early[1] - late[1] >= 3007, early[1] + " vs " + late[1]);
    }
  }

  @Test
  void decodedPropertyValuesAreCompactedAcrossStagesWithTheirNulls(@TempDir Path tempDir) {
    SyntheticCsrTable.Builder builder =
        SyntheticCsrTable.relationship("rowfilter2", 18, 2, 3)
            .direction(RelDirection.FWD, lists())
            .rows(5, DST_ROWS)
            .property("w", SyntheticScanTable.INT64_TYPE)
            .nextRelOffset(3007);
    for (int row = 0; row < 3007; row += 7) {
      builder.propertyNull(row);
    }
    try (MemoryScope scope = MemoryScope.create("rel-row-filter-stages", ScopeRole.QUERY);
        SyntheticCsrTable.Built built = builder.build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      List<String> all = scan(table, governor, scope, null);
      assertEquals(3007, all.size());
      assertTrue(all.stream().anyMatch(row -> row.endsWith(" null")), "the fixture has nulls");
      LongPredicate first = value -> value % 2 == 1;
      LongPredicate second = value -> value % 3 == 1;
      List<String> expected = new ArrayList<>();
      for (String row : all) {
        String value = row.substring(row.lastIndexOf(' ') + 1);
        if (!value.equals("null")
            && first.test(Long.parseLong(value))
            && second.test(Long.parseLong(value))) {
          expected.add(row);
        }
      }
      long[] compacted = new long[1];
      assertEquals(
          expected, scan(table, governor, scope, new TwoStageFilter(first, second), compacted));
      assertTrue(compacted[0] > 0, "survivor values are compacted, not decoded again");
      // A null-keeping stage after a dropping one: the compacted validity must follow its rows.
      List<String> nullsKept =
          scan(table, governor, scope, new NullKeepingFilter(value -> value % 5 == 0));
      List<String> expectedNulls = new ArrayList<>();
      for (String row : all) {
        String value = row.substring(row.lastIndexOf(' ') + 1);
        if (value.equals("null") || Long.parseLong(value) % 5 == 0) {
          expectedNulls.add(row);
        }
      }
      assertEquals(expectedNulls, nullsKept);
    }
  }

  /**
   * Two stages over slot 2: one keeps odd values, the other reads the served parent and keeps a row
   * when its value plus its parent's position is not a multiple of three. {@code parentStage} is
   * the stage that reads the parent. The parent stage checks that its runs ascend, are not empty,
   * cover every row and name distinct ascending parents.
   */
  private record ParentFilter(int parentStage) implements ScanRowFilter {

    @Override
    public boolean active() {
      return true;
    }

    @Override
    public int stages() {
      return 2;
    }

    @Override
    public boolean reads(int stage, int slot) {
      return reads(slot);
    }

    @Override
    public boolean reads(int slot) {
      return slot == 2;
    }

    @Override
    public boolean readsParents(int stage) {
      return stage == parentStage;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      VectorView view = output.vector(2).view();
      int passing = 0;
      for (int row = 0; row < count; row++) {
        if (view.isValid(row) && view.getLong(row) % 2 == 1) {
          kept[passing++] = row;
        }
      }
      return passing;
    }

    @Override
    public int filter(
        int stage, DataChunk output, int count, int[] kept, ServedParentRuns parents) {
      VectorView view = output.vector(2).view();
      int passing = 0;
      int previous = -1;
      for (int run = 0; run < parents.count(); run++) {
        assertEquals(run == 0 ? 0 : parents.end(run - 1), parents.start(run));
        assertTrue(parents.end(run) > parents.start(run), "a run is not empty");
        assertTrue(parents.position(run) > previous, "runs name ascending parents");
        previous = parents.position(run);
        for (int row = parents.start(run); row < parents.end(run); row++) {
          if (view.isValid(row) && (view.getLong(row) + parents.position(run)) % 3 != 0) {
            kept[passing++] = row;
          }
        }
      }
      assertEquals(count, parents.count() == 0 ? 0 : parents.end(parents.count() - 1));
      return passing;
    }
  }

  @Test
  void aStageThatReadsParentsSeesItsRowsGroupedByServedParent(@TempDir Path tempDir) {
    try (MemoryScope scope = MemoryScope.create("rel-row-filter-parents", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("rowfilter3", 18, 2, 3)
                .direction(RelDirection.FWD, lists())
                .rows(5, DST_ROWS)
                .property("w", SyntheticScanTable.INT64_TYPE)
                .nextRelOffset(3007)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      List<String> all = scan(table, governor, scope, null);
      List<String> expected = new ArrayList<>();
      for (String row : all) {
        String[] fields = row.split(" ");
        long parent = Long.parseLong(fields[0]);
        long value = Long.parseLong(fields[2]);
        if (value % 2 == 1 && (value + parent) % 3 != 0) {
          expected.add(row);
        }
      }
      assertTrue(expected.size() > 100 && expected.size() < all.size(), "a selective fixture");
      for (int parentStage : new int[] {0, 1}) {
        assertEquals(
            expected,
            scan(table, governor, scope, new ParentFilter(parentStage)),
            "parent stage " + parentStage);
      }
    }
  }

  /** Stage 0 keeps nulls and values passing {@code keep}; stage 1 keeps every row. */
  private record NullKeepingFilter(LongPredicate keep) implements ScanRowFilter {

    @Override
    public boolean active() {
      return true;
    }

    @Override
    public int stages() {
      return 2;
    }

    @Override
    public boolean reads(int stage, int slot) {
      return reads(slot);
    }

    @Override
    public boolean reads(int slot) {
      return slot == 2;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      VectorView view = output.vector(2).view();
      int passing = 0;
      for (int row = 0; row < count; row++) {
        if (stage == 1 || !view.isValid(row) || keep.test(view.getLong(row))) {
          kept[passing++] = row;
        }
      }
      return passing;
    }
  }
}
