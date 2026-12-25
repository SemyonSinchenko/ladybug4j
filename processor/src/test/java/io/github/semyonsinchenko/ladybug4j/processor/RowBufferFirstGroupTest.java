package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.ExecutionRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A row buffer's first buffers are one buffer group when the group costs no more bytes than
 * separate buffers, so a one-row result batch of string columns costs one owner arena; a buffer
 * that grows leaves the group, and the group is released when its last member left it.
 */
class RowBufferFirstGroupTest {

  private static final List<VectorLayout> LAYOUTS =
      List.of(VectorLayout.utf8(true), VectorLayout.utf8(true), VectorLayout.utf8(true));
  private static final int BATCH = 1024;

  /** Appends {@code rows} rows of ("r" + row, "s" + row, "t" + row) in batches. */
  private static void append(
      RowBuffer buffer, long rows, MemoryGovernor governor, MemoryScope scope) {
    DataChunkState state = DataChunkState.create(BATCH, governor, scope);
    ValueVector names = ValueVector.allocate(LAYOUTS.get(0), BATCH, state, governor, scope);
    ValueVector first = ValueVector.allocate(LAYOUTS.get(1), BATCH, state, governor, scope);
    ValueVector second = ValueVector.allocate(LAYOUTS.get(2), BATCH, state, governor, scope);
    int[] positions = new int[BATCH];
    for (int i = 0; i < BATCH; i++) {
      positions[i] = i;
    }
    try {
      for (long done = 0; done < rows; done += BATCH) {
        int count = (int) Math.min(BATCH, rows - done);
        names.resetForReuse();
        first.resetForReuse();
        second.resetForReuse();
        for (int i = 0; i < count; i++) {
          names.appendUtf8(i, ("r" + (done + i)).getBytes(StandardCharsets.UTF_8));
          first.appendUtf8(i, ("s" + (done + i)).getBytes(StandardCharsets.UTF_8));
          second.appendUtf8(i, ("t" + (done + i)).getBytes(StandardCharsets.UTF_8));
        }
        names.setBaseAndCount(0, count);
        first.setBaseAndCount(0, count);
        second.setBaseAndCount(0, count);
        buffer.append(
            new VectorView[] {names.view(), first.view(), second.view()},
            new int[] {0, 0, 0},
            new int[][] {positions},
            count);
      }
    } finally {
      names.close();
      first.close();
      second.close();
      state.close();
    }
  }

  @Test
  void aOneRowBufferHasOneOwner() {
    MemoryGovernor vectors = new MemoryGovernor(1L << 30, new MemoryMetrics());
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(1L << 30, metrics);
    try (MemoryScope scope = MemoryScope.create("first-group", ScopeRole.QUERY)) {
      try (RowBuffer buffer =
          new RowBuffer(LAYOUTS, governor, scope, Limits.DEFAULT_VECTOR_CAPACITY)) {
        append(buffer, 1, vectors, scope);
        assertEquals(1, metrics.snapshot().ownersAllocated(), "one group owner");
        assertEquals(1, metrics.snapshot().arenasCreated(), "one owner arena");
        assertArrayEquals("r0".getBytes(StandardCharsets.UTF_8), buffer.bytesAt(0, 0));
        assertArrayEquals("s0".getBytes(StandardCharsets.UTF_8), buffer.bytesAt(0, 1));
        assertArrayEquals("t0".getBytes(StandardCharsets.UTF_8), buffer.bytesAt(0, 2));
        RowBuffer.Published values = buffer.retainForPublication(0, RowBuffer.Part.OFFSETS);
        RowBuffer.Published bytes = buffer.retainForPublication(2, RowBuffer.Part.BYTES);
        assertTrue(bytes.offset() > values.offset(), "members are slices of one allocation");
        values.retain().close();
        bytes.retain().close();
      }
      assertEquals(1, metrics.snapshot().arenasClosed());
    }
    assertEquals(0, governor.outstandingBytes());
    assertEquals(0, vectors.outstandingBytes());
  }

  @Test
  void buffersThatGrowLeaveTheGroupAndKeepTheirRows() {
    MemoryGovernor vectors = new MemoryGovernor(1L << 30, new MemoryMetrics());
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(1L << 30, metrics);
    long rows = 20_000;
    try (MemoryScope scope = MemoryScope.create("first-group", ScopeRole.QUERY)) {
      try (RowBuffer buffer =
          new RowBuffer(LAYOUTS, governor, scope, Limits.DEFAULT_VECTOR_CAPACITY)) {
        append(buffer, rows, vectors, scope);
        assertEquals(rows, buffer.rows());
        for (long row : new long[] {0, 2047, 2048, rows - 1}) {
          assertArrayEquals(("r" + row).getBytes(StandardCharsets.UTF_8), buffer.bytesAt(row, 0));
          assertArrayEquals(("s" + row).getBytes(StandardCharsets.UTF_8), buffer.bytesAt(row, 1));
          assertArrayEquals(("t" + row).getBytes(StandardCharsets.UTF_8), buffer.bytesAt(row, 2));
        }
        // Every member grew, so the group was released: only the grown buffers stay allocated,
        // one owner per column buffer.
        assertEquals(governor.outstandingBytes(), buffer.allocatedBytes());
        assertEquals(9, metrics.snapshot().ownersOutstanding());
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void buffersThatGrowAsRegionMembersKeepEveryRow() {
    MemoryGovernor vectors = new MemoryGovernor(1L << 30, new MemoryMetrics());
    MemoryGovernor governor =
        new MemoryGovernor(
            1L << 30, new MemoryMetrics(), ExecutionRegion.Settings.defaults(1L << 30));
    long rows = 20_000;
    try (MemoryScope scope = MemoryScope.create("first-group", ScopeRole.QUERY)) {
      try (RowBuffer buffer =
          new RowBuffer(LAYOUTS, governor, scope, Limits.DEFAULT_VECTOR_CAPACITY)) {
        append(buffer, rows, vectors, scope);
        assertEquals(rows, buffer.rows());
        // Every grown region member keeps the rows, validity bits and offsets copied into it.
        for (long row = 0; row < rows; row++) {
          assertArrayEquals(("r" + row).getBytes(StandardCharsets.UTF_8), buffer.bytesAt(row, 0));
          assertArrayEquals(("t" + row).getBytes(StandardCharsets.UTF_8), buffer.bytesAt(row, 2));
        }
      }
      governor.close();
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void aFixedWidthColumnThatFillsAPowerOfTwoKeepsSeparateBuffers() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(1L << 30, metrics);
    List<VectorLayout> layouts = List.of(VectorLayout.fixedWidth(8, true));
    MemoryGovernor vectors = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("first-group", ScopeRole.QUERY)) {
      DataChunkState state = DataChunkState.create(1, vectors, scope);
      ValueVector numbers = ValueVector.allocate(layouts.get(0), 1, state, vectors, scope);
      numbers.openWriteView(0, 1).setLong(0, 42);
      numbers.setBaseAndCount(0, 1);
      try (RowBuffer buffer =
          new RowBuffer(layouts, governor, scope, Limits.DEFAULT_VECTOR_CAPACITY)) {
        buffer.append(new VectorView[] {numbers.view()}, new int[] {0}, new int[][] {{0}}, 1);
        // 2048 values fill 16 KiB exactly; with the validity a group would round up to 32 KiB.
        assertEquals(2, metrics.snapshot().ownersAllocated(), "validity and values apart");
        assertEquals(42, buffer.getFixed(0, 0));
      } finally {
        numbers.close();
        state.close();
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void aDeniedFirstAllocationLeavesNothingAllocated() {
    MemoryGovernor vectors = new MemoryGovernor(1L << 30, new MemoryMetrics());
    MemoryGovernor tight = new MemoryGovernor(1024, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("first-group", ScopeRole.QUERY)) {
      try (RowBuffer buffer =
          new RowBuffer(LAYOUTS, tight, scope, Limits.DEFAULT_VECTOR_CAPACITY)) {
        assertThrows(MemoryLimitExceededException.class, () -> append(buffer, 1, vectors, scope));
        assertEquals(0, buffer.rows());
        assertEquals(0, tight.outstandingBytes());
      }
    }
    assertEquals(0, tight.outstandingBytes());
    assertEquals(0, vectors.outstandingBytes());
  }
}
