package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * One-parent expansion over synthetic CSR groups: contiguous list ranges, zero-child omission,
 * cursor resume inside a list, a data region larger than the {@code NODE_GROUP_SIZE} header cap,
 * windows of adjacent short lists served through one neighbor run, and list slices that partition
 * every list.
 */
class CsrSyntheticExpansionTest {

  @Test
  void dataRowsBeyondTheNodeGroupCapDrainInCheckedLongBatches(@TempDir Path tempDir) {
    int length = NativeFormat.NODE_GROUP_SIZE + 1;
    long[] neighbors = new long[length];
    for (int i = 0; i < length; i++) {
      neighbors[i] = i;
    }
    try (MemoryScope scope = MemoryScope.create("csr-long-list", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("longlist", 200, 2, 3)
                .rows(1, length)
                .direction(RelDirection.FWD, new long[][] {neighbors})
                .nextRelOffset(length)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      assertEquals(
          length, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        bound.reset(1);
        ids.setId(0, new InternalId(2, 0));
        out.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        out.setVector(
            1,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          scan.init(ids);
          long next = 0;
          int batches = 0;
          while (true) {
            int count = scan.next(out);
            if (count < 0) {
              break;
            }
            batches++;
            assertTrue(count <= Limits.DEFAULT_VECTOR_CAPACITY);
            assertEquals(1, scan.servedParentCount());
            assertEquals(0, scan.prefixOffsets()[0]);
            assertEquals(count, scan.prefixOffsets()[1]);
            PackedChildSlices packed = out.state().packedSlices();
            assertEquals(1, packed.parentCount());
            assertEquals(count, packed.childCount());
            for (int row = 0; row < count; row++) {
              assertEquals(next++, out.vector(0).getId(row).offset());
              assertEquals(next - 1, out.vector(1).getId(row).offset());
            }
          }
          assertEquals(length, next);
          assertEquals(
              (length + Limits.DEFAULT_VECTOR_CAPACITY - 1) / Limits.DEFAULT_VECTOR_CAPACITY,
              batches);
          assertEquals(length, scan.metrics().childrenEmitted());
          assertEquals(batches, scan.metrics().parentsServed());
        }
      } finally {
        bound.close();
        out.close();
      }
    }
  }

  @Test
  void aLongListResumesBeforeTheNextParentIsServed(@TempDir Path tempDir) {
    long[][] fwd = new long[2][];
    long[] first = new long[3000];
    for (int i = 0; i < first.length; i++) {
      first[i] = i;
    }
    fwd[0] = first;
    fwd[1] = new long[] {5000, 5001};
    try (MemoryScope scope = MemoryScope.create("csr-resume", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("resume", 201, 2, 6000)
                .rows(2, 6000)
                .direction(RelDirection.FWD, fwd)
                .nextRelOffset(3002)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        bound.reset(2);
        ids.setId(0, new InternalId(2, 0));
        ids.setId(1, new InternalId(2, 1));
        out.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        out.setVector(
            1,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          scan.init(ids);

          assertEquals(2048, scan.next(out));
          assertEquals(1, scan.servedParentCount());
          assertEquals(0L, scan.prefixOffsets()[0]);
          assertEquals(2048L, scan.prefixOffsets()[1]);

          assertEquals(954, scan.next(out));
          assertEquals(2, scan.servedParentCount());
          assertEquals(0L, scan.prefixOffsets()[0]);
          assertEquals(952L, scan.prefixOffsets()[1]);
          assertEquals(954L, scan.prefixOffsets()[2]);
          assertEquals(5000, out.vector(0).getId(952).offset());
          assertEquals(5001, out.vector(0).getId(953).offset());
          assertEquals(-1, scan.next(out));
        }
      } finally {
        bound.close();
        out.close();
      }
    }
  }

  @Test
  void adjacentShortListsServeEachParentThroughOneNeighborRun(@TempDir Path tempDir) {
    int nodes = 3000;
    int dst = 97;
    long[][] fwd = new long[nodes][];
    long children = 0;
    for (int node = 0; node < nodes; node++) {
      fwd[node] = new long[node % 5];
      for (int j = 0; j < fwd[node].length; j++) {
        fwd[node][j] = (node * 7L + j) % dst;
      }
      children += fwd[node].length;
    }
    // Ascending bound nodes with two duplicated parents, one with and one without children.
    List<Integer> bound = new ArrayList<>();
    for (int node = 0; node < 2000; node++) {
      bound.add(node);
      if (node == 3 || node == 10) {
        bound.add(node);
      }
    }
    List<String> expected = new ArrayList<>();
    for (int position = 0; position < bound.size(); position++) {
      for (long neighbor : fwd[bound.get(position)]) {
        expected.add(position + " " + neighbor);
      }
    }
    try (MemoryScope scope = MemoryScope.create("csr-adjacent", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("adjacent", 202, 2, 3)
                .rows(nodes, dst)
                .direction(RelDirection.FWD, fwd)
                .nextRelOffset(children)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunk boundChunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(),
                boundChunk.capacity(),
                boundChunk.state(),
                governor,
                scope);
        boundChunk.setVector(0, ids);
        boundChunk.reset(bound.size());
        for (int i = 0; i < bound.size(); i++) {
          ids.setId(i, new InternalId(2, bound.get(i)));
        }
        for (int slot = 0; slot < 2; slot++) {
          out.setVector(
              slot,
              ValueVector.allocate(
                  VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        }
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          scan.init(ids);
          List<String> actual = new ArrayList<>();
          int batches = 0;
          int served = 0;
          while (true) {
            int count = scan.next(out);
            if (count < 0) {
              break;
            }
            batches++;
            PackedChildSlices packed = out.state().packedSlices();
            assertEquals(count, packed.childCount());
            for (int parent = 0; parent < packed.parentCount(); parent++) {
              assertTrue(packed.parentChildCount(parent) > 0, "a served parent has rows");
              int start = (int) packed.parentChildStart(parent);
              for (int child = start; child < start + packed.parentChildCount(parent); child++) {
                actual.add(
                    packed.parentPosition(parent) + " " + out.vector(0).getId(child).offset());
              }
            }
            served += packed.parentCount();
          }
          assertEquals(expected, actual);
          assertTrue(batches > 1, "the lists span several batches");
          // One pin per neighbor run and page: far fewer than one run per served list.
          assertTrue(
              scan.metrics().pagePins() < served / 4,
              scan.metrics().pagePins() + " pins for " + served + " served lists");
        }
      } finally {
        boundChunk.close();
        out.close();
      }
    }
  }

  @Test
  void listSlicesPartitionEveryListOnce(@TempDir Path tempDir) {
    int nodes = 3000;
    int dst = 97;
    long[][] fwd = new long[nodes][];
    long children = 0;
    for (int node = 0; node < nodes; node++) {
      // Short adjacent lists, and two lists that resume across batches.
      int length = node == 7 ? 5000 : node == 2900 ? 2049 : node % 5;
      fwd[node] = new long[length];
      for (int j = 0; j < length; j++) {
        fwd[node][j] = (node * 7L + j) % dst;
      }
      children += length;
    }
    List<String> expected = new ArrayList<>();
    for (int node = 0; node < nodes; node++) {
      for (long neighbor : fwd[node]) {
        expected.add(node + " " + neighbor);
      }
    }
    expected.sort(null);
    try (MemoryScope scope = MemoryScope.create("csr-slices", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("slices", 203, 2, 3)
                .rows(nodes, dst)
                .direction(RelDirection.FWD, fwd)
                .nextRelOffset(children)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      ReadSnapshot snapshot = TestReads.snapshot(table);
      assertEquals(children, table.storedListRows(snapshot, governor, RelDirection.FWD, 0, nodes));
      assertEquals(5000, table.storedListRows(snapshot, governor, RelDirection.FWD, 7, 8));
      assertEquals(
          fwd[0].length + fwd[1].length + fwd[2].length,
          table.storedListRows(snapshot, governor, RelDirection.FWD, 0, 3));
      long tail = 0;
      for (int node = 2900; node < nodes; node++) {
        tail += fwd[node].length;
      }
      assertEquals(tail, table.storedListRows(snapshot, governor, RelDirection.FWD, 2900, 3000));
      assertEquals(0, table.storedListRows(snapshot, governor, RelDirection.FWD, 5, 5));
      assertArrayEquals(
          new long[] {7, 5000, 2900, 2049},
          table.longLists(snapshot, governor, RelDirection.FWD, 0, nodes, 2048));
      assertArrayEquals(
          new long[] {7, 5000}, table.longLists(snapshot, governor, RelDirection.FWD, 0, 2900, 4));
      assertArrayEquals(
          new long[0], table.longLists(snapshot, governor, RelDirection.FWD, 0, nodes, 5000));
      DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunk boundChunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(),
                boundChunk.capacity(),
                boundChunk.state(),
                governor,
                scope);
        boundChunk.setVector(0, ids);
        for (int slot = 0; slot < 2; slot++) {
          out.setVector(
              slot,
              ValueVector.allocate(
                  VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        }
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
          // At most 1, 2, 3 or 7 slices per list, one per 1,000 rows begun: the 5,000-row list
          // is cut into up to 5, the 2,049-row list into up to 3, short lists stay whole in slice
          // 0.
          for (int slices : new int[] {1, 2, 3, 7}) {
            List<String> actual = new ArrayList<>();
            for (int slice = 0; slice < slices; slice++) {
              scan.sliceLists(slice, slices, 1000);
              long sliceRows = 0;
              for (int first = 0; first < nodes; first += boundChunk.capacity()) {
                int count = Math.min(boundChunk.capacity(), nodes - first);
                boundChunk.reset(count);
                for (int i = 0; i < count; i++) {
                  ids.setId(i, new InternalId(2, first + i));
                }
                scan.init(ids);
                while (true) {
                  int rows = scan.next(out);
                  if (rows < 0) {
                    break;
                  }
                  sliceRows += rows;
                  PackedChildSlices packed = out.state().packedSlices();
                  for (int parent = 0; parent < packed.parentCount(); parent++) {
                    int start = (int) packed.parentChildStart(parent);
                    int node = first + packed.parentPosition(parent);
                    for (int child = start;
                        child < start + packed.parentChildCount(parent);
                        child++) {
                      actual.add(node + " " + out.vector(0).getId(child).offset());
                    }
                  }
                }
              }
              // Slice 0 keeps every short list; a later slice keeps only slices of long lists.
              long shortRows = children - 5000 - 2049;
              long longRows =
                  slice < RelTableScan.listSlices(5000, slices, 1000)
                      ? (slice + 1) * 5000L / RelTableScan.listSlices(5000, slices, 1000)
                          - slice * 5000L / RelTableScan.listSlices(5000, slices, 1000)
                      : 0;
              longRows +=
                  slice < RelTableScan.listSlices(2049, slices, 1000)
                      ? (slice + 1) * 2049L / RelTableScan.listSlices(2049, slices, 1000)
                          - slice * 2049L / RelTableScan.listSlices(2049, slices, 1000)
                      : 0;
              assertEquals(
                  longRows + (slice == 0 ? shortRows : 0), sliceRows, slices + "/" + slice);
            }
            actual.sort(null);
            assertEquals(expected, actual, slices + " slices");
          }
          scan.sliceLists(0, 1, 1000);
        }
      } finally {
        boundChunk.close();
        out.close();
      }
    }
  }
}
