package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The per-edge fast path of {@code RelTableScanState.expandRun} (no visibility tracking, no
 * neighbor mask) emits exactly what the general path emits: the same graph scanned without a mask
 * and with an enabled mask that admits every neighbor gives equal neighbor IDs, rel IDs, served
 * parents, prefix offsets and counters.
 */
class CsrFastPathDifferentialTest {

  private static final int NODES = 300;
  private static final int NEIGHBORS = 5000;

  @Test
  void fastAndGeneralPathsEmitTheSameBatches(@TempDir Path tempDir) {
    Random random = new Random(1351);
    long[][] fwd = new long[NODES][];
    long rels = 0;
    for (int node = 0; node < NODES; node++) {
      // Degrees 0..7 mostly, with a few lists longer than one batch.
      int degree = node % 97 == 5 ? 2500 + random.nextInt(2000) : random.nextInt(8);
      fwd[node] = new long[degree];
      for (int i = 0; i < degree; i++) {
        fwd[node][i] = random.nextInt(NEIGHBORS);
      }
      rels += degree;
    }
    try (MemoryScope scope = MemoryScope.create("csr-fast-path", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("fastpath", 202, 2, NEIGHBORS)
                .rows(NODES, NEIGHBORS)
                .direction(RelDirection.FWD, fwd)
                .nextRelOffset(rels)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      SemiMask admitAll = TestSemiMasks.create(NEIGHBORS - 1);
      admitAll.maskRange(0, NEIGHBORS);
      admitAll.enable();
      List<long[]> fast = drain(table, null, governor, scope);
      List<long[]> general = drain(table, admitAll, governor, scope);
      assertEquals(general.size(), fast.size(), "batch count");
      for (int i = 0; i < fast.size(); i++) {
        assertArrayEquals(general.get(i), fast.get(i), "batch " + i);
      }
    }
  }

  /** Every batch of a full bound-batch scan, flattened into one array per batch for comparison. */
  private static List<long[]> drain(
      RelTable table, SemiMask mask, MemoryGovernor governor, MemoryScope scope) {
    List<long[]> batches = new ArrayList<>();
    DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    try {
      ValueVector ids =
          ValueVector.allocate(
              VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
      bound.setVector(0, ids);
      bound.reset(NODES);
      for (int node = 0; node < NODES; node++) {
        ids.setId(node, new InternalId(2, node));
      }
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
              TestReads.snapshot(table),
              RelDirection.FWD,
              List.of(0, 1),
              mask,
              null,
              governor,
              scope)) {
        scan.init(ids);
        while (true) {
          int count = scan.next(out);
          if (count < 0) {
            break;
          }
          int parents = scan.servedParentCount();
          long[] batch = new long[2 + 2 * count + 2 * parents + 1];
          int at = 0;
          batch[at++] = count;
          batch[at++] = parents;
          for (int row = 0; row < count; row++) {
            batch[at++] = out.vector(0).getId(row).offset();
            batch[at++] = out.vector(1).getId(row).offset();
          }
          int[] served = scan.servedParentPositions();
          long[] prefix = scan.prefixOffsets();
          for (int p = 0; p < parents; p++) {
            batch[at++] = served[p];
            batch[at++] = prefix[p + 1];
          }
          batch[at] = scan.metrics().childrenEmitted();
          batches.add(batch);
        }
      }
    } finally {
      bound.close();
      out.close();
    }
    return batches;
  }
}
