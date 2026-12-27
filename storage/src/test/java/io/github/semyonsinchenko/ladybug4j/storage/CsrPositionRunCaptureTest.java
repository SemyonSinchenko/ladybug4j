package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.BoundCapture;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Provider contract "Capture of bound position runs" over a synthetic CSR table: a run of bound
 * positions serves the same parents and children as a matching capture of a selection over the same
 * positions, skips nulls and other tables, keeps equal offsets in the run's order, and rejects a
 * position outside the bound vector before any decode.
 */
class CsrPositionRunCaptureTest {

  private static final int NODES = 40;

  /** "position:neighbour" per child of every batch, in served order. */
  private static List<String> drain(RelTableScanState scan, DataChunk out) {
    List<String> rows = new ArrayList<>();
    while (true) {
      int count = scan.next(out);
      if (count < 0) {
        return rows;
      }
      for (int parent = 0; parent < scan.servedParentCount(); parent++) {
        for (long child = scan.prefixOffsetAt(parent);
            child < scan.prefixOffsetAt(parent + 1);
            child++) {
          rows.add(scan.servedParentAt(parent) + ":" + out.vector(0).getId((int) child).offset());
        }
      }
    }
  }

  @Test
  void aRunServesWhatAMatchingCaptureOfTheSamePositionsServes(@TempDir Path tempDir) {
    long[][] fwd = new long[NODES][];
    long children = 0;
    for (int node = 0; node < NODES; node++) {
      fwd[node] = new long[node % 4 == 1 ? 0 : 1 + node % 3];
      for (int j = 0; j < fwd[node].length; j++) {
        fwd[node][j] = (node * 5L + j) % 17;
      }
      children += fwd[node].length;
    }
    try (MemoryScope scope = MemoryScope.create("csr-position-run", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("runs", 210, 2, 3)
                .rows(NODES, 17)
                .direction(RelDirection.FWD, fwd)
                .nextRelOffset(children)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(true), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        out.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        // Positions 0-9: nodes 12, 3, null, 30, other-table 5, 7, 3 (again), 0, 21, 2.
        long[] offsets = {12, 3, -1, 30, 5, 7, 3, 0, 21, 2};
        bound.reset(offsets.length);
        for (int position = 0; position < offsets.length; position++) {
          if (position == 2) {
            ids.setNull(position);
          } else {
            ids.setId(position, new InternalId(position == 4 ? 9 : 2, offsets[position]));
          }
        }
        try (RelTableScanState scan =
            table.scan(TestReads.snapshot(table), RelDirection.FWD, List.of(0), governor, scope)) {
          assertTrue(scan.capturesPositionRuns());
          scan.init(ids, BoundCapture.MATCHING_NON_NULL);
          List<String> selected = drain(scan, out);

          int[] all = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
          scan.init(ids, all, all.length);
          assertEquals(selected, drain(scan, out), "the run equals the matching capture");

          // A suffix in another order: equal offsets (positions 6 and 1, node 3) keep run order.
          int[] run = {9, 6, 2, 4, 1, 3, 0};
          scan.init(ids, run, run.length);
          List<String> expected = new ArrayList<>();
          for (int position : new int[] {9, 6, 1, 0, 3}) {
            for (long neighbour : fwd[(int) offsets[position]]) {
              expected.add(position + ":" + neighbour);
            }
          }
          assertEquals(expected, drain(scan, out));

          int[] outside = {1, bound.capacity()};
          assertThrows(IndexOutOfBoundsException.class, () -> scan.init(ids, outside, 2));
        }
      } finally {
        bound.close();
        out.close();
      }
    }
  }
}
