package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * A row buffer keeps its allocated bytes as a running sum, so the grant checks of spillable
 * consumers read it in constant time, and defers the copies it records to the shared metrics: after
 * every append of a randomized sequence the running sum equals the walk over every buffer, the
 * deferred copies stay below the flush threshold, and closing records all of them.
 */
class RowBufferRunningBytesTest {

  private static final int BATCH = 1024;

  @Test
  void runningBytesEqualTheWalkAndCopiesAreRecordedByClose() {
    for (long seed = 1; seed <= 6; seed++) {
      check(seed, List.of(VectorLayout.utf8(true), VectorLayout.fixedWidth(8, true)), 64);
      check(seed, List.of(VectorLayout.fixedWidth(4, true), VectorLayout.booleanLayout(true)), 1);
      check(
          seed,
          List.of(
              VectorLayout.utf8(true),
              VectorLayout.utf8(true),
              VectorLayout.internalId(true),
              VectorLayout.fixedWidth(16, true)),
          2048);
    }
  }

  private static void check(long seed, List<VectorLayout> layouts, long initialRows) {
    Random random = new Random(seed);
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(1L << 31, metrics);
    MemoryGovernor vectors = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("running-bytes", ScopeRole.QUERY);
        MemoryScope vectorScope = MemoryScope.create("vectors", ScopeRole.QUERY)) {
      DataChunkState state = DataChunkState.create(BATCH, vectors, vectorScope);
      ValueVector[] columns = new ValueVector[layouts.size()];
      for (int c = 0; c < columns.length; c++) {
        columns[c] = ValueVector.allocate(layouts.get(c), BATCH, state, vectors, vectorScope);
      }
      int[] positions = new int[BATCH];
      for (int i = 0; i < BATCH; i++) {
        positions[i] = i;
      }
      VectorView[] views = new VectorView[columns.length];
      int[] chunkOf = new int[columns.length];
      RowBuffer buffer =
          random.nextBoolean()
              ? new RowBuffer(layouts, governor, scope, initialRows)
              : RowBuffer.forHashTable(layouts, governor, scope, initialRows);
      long recordedBefore = metrics.snapshot().resultCopyBytes();
      try {
        assertEquals(buffer.allocatedBytesByWalk(), buffer.allocatedBytes());
        for (int step = 0; step < 60; step++) {
          int count = random.nextInt(4) == 0 ? 1 + random.nextInt(BATCH) : 1 + random.nextInt(8);
          fill(columns, layouts, count, random);
          for (int c = 0; c < columns.length; c++) {
            views[c] = columns[c].view();
          }
          buffer.append(views, chunkOf, new int[][] {positions}, count);
          assertEquals(buffer.allocatedBytesByWalk(), buffer.allocatedBytes(), "step " + step);
          long recorded = metrics.snapshot().resultCopyBytes() - recordedBefore;
          assertTrue(recorded <= buffer.copiedBytes());
          assertTrue(buffer.copiedBytes() - recorded < RowBuffer.COPY_FLUSH_BYTES);
        }
      } finally {
        buffer.close();
        for (ValueVector column : columns) {
          column.close();
        }
        state.close();
      }
      assertEquals(0, buffer.allocatedBytes());
      assertEquals(buffer.copiedBytes(), metrics.snapshot().resultCopyBytes() - recordedBefore);
    }
  }

  private static void fill(
      ValueVector[] columns, List<VectorLayout> layouts, int count, Random random) {
    for (int c = 0; c < columns.length; c++) {
      ValueVector column = columns[c];
      column.resetForReuse();
      VectorLayout layout = layouts.get(c);
      for (int i = 0; i < count; i++) {
        if (random.nextInt(10) == 0) {
          column.setNull(i);
        } else if (layout.equals(VectorLayout.utf8(true))) {
          byte[] text = new byte[random.nextInt(random.nextInt(8) == 0 ? 400 : 12)];
          random.nextBytes(text);
          for (int b = 0; b < text.length; b++) {
            text[b] = (byte) ('a' + (text[b] & 15));
          }
          column.appendUtf8(i, text);
        } else if (layout.equals(VectorLayout.internalId(true))) {
          column.setId(i, new InternalId(random.nextInt(4), random.nextInt(1 << 20)));
        } else if (layout.equals(VectorLayout.booleanLayout(true))) {
          column.setBoolean(i, random.nextBoolean());
        } else if (layout.equals(VectorLayout.fixedWidth(16, true))) {
          column.setInt128(i, random.nextLong(), random.nextLong());
        } else if (layout.equals(VectorLayout.fixedWidth(4, true))) {
          column.setInt(i, random.nextInt());
        } else {
          column.setLong(i, random.nextLong());
        }
      }
      column.setBaseAndCount(0, count);
    }
  }
}
