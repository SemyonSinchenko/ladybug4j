package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Scan predicates over relationship properties (change 126): the property slot decodes first, the
 * rows that fail are dropped with their neighbor IDs, parents left without rows are no longer
 * served, and the emitted rows equal an unfiltered scan followed by the same filter.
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
                    + property.getLong(child));
          }
        }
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
}
