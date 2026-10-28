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
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * One-parent expansion over synthetic CSR groups: contiguous list ranges, zero-child omission,
 * cursor resume inside a list, and a data region larger than the {@code NODE_GROUP_SIZE} header
 * cap.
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
}
